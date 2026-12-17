package eu.kanade.tachiyomi.data.backup.restore

import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.data.backup.create.BackupDestination
import eu.kanade.tachiyomi.data.backup.create.BackupOptions
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupAnime
import eu.kanade.tachiyomi.data.backup.models.BackupAnimeHistory
import eu.kanade.tachiyomi.data.backup.models.BackupAnimeSource
import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupEpisode
import eu.kanade.tachiyomi.data.backup.models.BackupHistory
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.BackupSource
import eu.kanade.tachiyomi.data.backup.models.StringPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.StringSetPreferenceValue
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test

class ReviewedBackupPresentationTest {
    private val json = Json { allowStructuredMapKeys = true }

    @Test
    fun `excluding a section overrides both automatic additions and an explicit use backup choice`() {
        val manga = ReviewedBackupSection.MANGA.id("manga", "17")
        val anime = ReviewedBackupSection.ANIME.id("anime", "19")
        val setting = ReviewedBackupSection.APP_SETTINGS.id("theme")
        val entries = listOf(
            ReviewedBackupEntry(manga, "Manga", ReviewedBackupKind.CONFLICT),
            ReviewedBackupEntry(anime, "Anime", ReviewedBackupKind.ADDITION),
            ReviewedBackupEntry(setting, "Theme", ReviewedBackupKind.CONFLICT),
        )
        val choices = mapOf(manga to ReviewedBackupChoice.KEEP_DEVICE, setting to ReviewedBackupChoice.USE_BACKUP)

        reviewedRestoreChoices(entries, setOf(ReviewedBackupSection.MANGA), choices) shouldBe mapOf(
            manga to ReviewedBackupChoice.KEEP_DEVICE,
            anime to ReviewedBackupChoice.SKIP,
            setting to ReviewedBackupChoice.SKIP,
        )
        choices[setting] shouldBe ReviewedBackupChoice.USE_BACKUP
    }

    @Test
    fun `an included unresolved conflict remains unresolved instead of silently using the file`() {
        val id = ReviewedBackupSection.MANGA.id("manga", "17")
        val entries = listOf(ReviewedBackupEntry(id, "Title", ReviewedBackupKind.CONFLICT))

        reviewedRestoreChoices(entries, setOf(ReviewedBackupSection.MANGA), emptyMap()) shouldBe emptyMap()
    }

    @Test
    fun `selected counts use the selected stack and count outside favorites independently`() {
        val backup = Backup(
            backupManga = listOf(
                BackupManga(17, "manga", chapters = listOf(BackupChapter("chapter", "Chapter"))),
            ),
            backupAnime = listOf(
                BackupAnime(
                    19,
                    "anime",
                    favorite = false,
                    episodes = listOf(BackupEpisode("episode-1", "One"), BackupEpisode("episode-2", "Two")),
                ),
            ),
            backupPreferences = listOf(BackupPreference("theme", StringPreferenceValue("private-payload"))),
        )

        val selected = ReviewedBackupContents.from(backup, setOf(ReviewedBackupSection.ANIME))

        selected.manga shouldBe 0
        selected.chapters shouldBe 0
        selected.anime shouldBe 1
        selected.episodes shouldBe 2
        selected.outsideLibrary shouldBe 1
        selected.settings shouldBe 0
    }

    @Test
    fun `comparisons match source identity and summarize both media without retaining item payloads`() {
        val first = BackupManga(17, "/same", chapters = listOf(BackupChapter("one", "One", read = true)))
        val second = BackupManga(19, "/same", chapters = listOf(BackupChapter("two", "Two")))
        val anime = BackupAnime(23, "/anime", episodes = listOf(BackupEpisode("three", "Three", seen = true)))
        val local = Backup(backupManga = listOf(first, second), backupAnime = listOf(anime))
        val incoming = Backup(
            backupManga = listOf(first.copy(chapters = first.chapters + BackupChapter("four", "Four"))),
            backupAnime = listOf(anime.copy(episodes = emptyList())),
        )

        val comparisons = reviewedTitleComparisons(local, incoming)

        comparisons.getValue(first.reviewId()).device?.completed shouldBe 1
        comparisons.getValue(first.reviewId()).file.items shouldBe 2
        comparisons.containsKey(second.reviewId()) shouldBe false
        comparisons.getValue(anime.reviewId()).device?.completed shouldBe 1
        comparisons.getValue(anime.reviewId()).file.items shouldBe 0
    }

    @Test
    fun `durable result presentation excludes skipped titles and the original backup payload`() {
        val manga = BackupManga(17, "/excluded-title-url", "Excluded title")
        val anime = BackupAnime(19, "/included-title-url", "Included title")
        val setting = ReviewedBackupSection.APP_SETTINGS.id("__PRIVATE_token")
        val backup = Backup(
            backupManga = listOf(manga),
            backupAnime = listOf(anime),
            backupPreferences = listOf(BackupPreference(setting.key, StringPreferenceValue("secret-payload"))),
        )
        val entries = listOf(
            ReviewedBackupEntry(manga.reviewId(), manga.title, ReviewedBackupKind.CONFLICT),
            ReviewedBackupEntry(anime.reviewId(), anime.title, ReviewedBackupKind.ADDITION),
            ReviewedBackupEntry(setting, "Secret setting", ReviewedBackupKind.CONFLICT),
        )
        val plan = ReviewedBackupPlan(
            isLegacy = false,
            entries = entries,
            retainedChoices = mapOf(setting to ReviewedBackupChoice.SKIP),
            payload = backup,
            observations = entries.associate { it.id to "observation" },
            identity = ReviewedBackupIdentity("a".repeat(64), false, false),
            completed = emptySet(),
            providerGeneration = 1,
            privacyGeneration = 2,
            comparisons = reviewedTitleComparisons(backup, backup),
        )
        val contents = ReviewedBackupContents.from(backup, setOf(ReviewedBackupSection.ANIME))
        val metadata = ReviewedBackupJobPresentation.from(
            plan,
            mapOf(manga.reviewId() to ReviewedBackupChoice.SKIP),
            contents,
            "authority",
            "context",
        )
        val encoded = json.encodeToString(metadata)
        val decoded = json.decodeFromString<ReviewedBackupJobPresentation>(encoded)

        encoded.contains("secret-payload") shouldBe false
        encoded.contains("excluded-title-url") shouldBe false
        encoded.contains("Excluded title") shouldBe false
        encoded.contains("__PRIVATE_token") shouldBe false
        decoded.entries shouldBe listOf(entries[1])
        decoded.mangaSources shouldBe emptySet()
        decoded.animeSources shouldBe setOf(19L)
        decoded.authorization shouldBe "authority"
        decoded.context shouldBe "context"
        decoded.plan?.identity shouldBe plan.identity
        decoded.plan?.entries shouldBe emptyList()
        decoded.plan?.observations shouldBe emptyMap()
        decoded.plan?.payload shouldBe Backup()
        decoded.plan?.comparisons shouldBe emptyMap()
    }

    @Test
    fun `changing sections after a partial import does not restore synthetic skips from another selection`() {
        val fileHash = "b".repeat(64)
        val mangaIdentity = ReviewedBackupIdentity(fileHash, false, false, setOf(ReviewedBackupSection.MANGA))
        val animeIdentity = ReviewedBackupIdentity(fileHash, false, false, setOf(ReviewedBackupSection.ANIME))
        val manga = ReviewedBackupSection.MANGA.id("manga", "17").checkpointKey()
        val anime = ReviewedBackupSection.ANIME.id("anime", "19").checkpointKey()
        val partial = ReviewedBackupCheckpoint(
            mangaIdentity,
            mapOf(
                manga to ReviewedBackupCheckpointDecision("manga-observation", ReviewedBackupChoice.KEEP_DEVICE),
                anime to ReviewedBackupCheckpointDecision(null, ReviewedBackupChoice.SKIP),
            ),
            completed = setOf(manga),
        )
        val storage = mapOf(mangaIdentity.storageKey(true) to Json.encodeToString(partial))

        storage[animeIdentity.storageKey(true)] shouldBe null
        val retained = Json.decodeFromString<ReviewedBackupCheckpoint>(storage.getValue(mangaIdentity.storageKey(true)))
        retained.identity shouldBe mangaIdentity
        retained.completed shouldBe setOf(manga)
        retained.decisions.getValue(manga).choice shouldBe ReviewedBackupChoice.KEEP_DEVICE
        retained.decisions.getValue(anime).choice shouldBe ReviewedBackupChoice.SKIP
        animeIdentity.fileHash shouldBe mangaIdentity.fileHash
    }

    @Test
    fun `legacy identity keeps its storage key and section order does not create a new journal`() {
        val hash = "c".repeat(64)
        val old = Json.decodeFromString<ReviewedBackupIdentity>(
            """{"fileHash":"$hash","includePrivateSettings":false,"includeExtensions":false}""",
        )
        val mangaFirst = old.copy(sections = linkedSetOf(ReviewedBackupSection.MANGA, ReviewedBackupSection.ANIME))
        val animeFirst = old.copy(sections = linkedSetOf(ReviewedBackupSection.ANIME, ReviewedBackupSection.MANGA))

        old.sections shouldBe null
        old.storageKey(true) shouldBe "$hash:false:false:true".encodeToByteArray().backupHash()
        mangaFirst.storageKey(true) shouldBe animeFirst.storageKey(true)
        (old.copy(sections = emptySet()).storageKey(true) == old.storageKey(true)) shouldBe false
    }

    @Test
    fun `a publication pending for another section selection blocks the same source before further writes`() {
        val manga = ReviewedBackupIdentity("d".repeat(64), false, false, setOf(ReviewedBackupSection.MANGA))
        val anime = manga.copy(sections = setOf(ReviewedBackupSection.ANIME))
        val pending = ReviewedBackupCheckpoint(
            manga,
            emptyMap(),
            emptySet(),
            publication = mapOf("completed-title" to "observation"),
        )

        pending.blocksOtherSelection(anime) shouldBe true
        pending.blocksOtherSelection(manga) shouldBe false
        pending.blocksOtherSelection(anime.copy(fileHash = "e".repeat(64))) shouldBe false
        pending.copy(publication = emptyMap()).blocksOtherSelection(anime) shouldBe false
    }

    @Test
    fun `terminal publication failure remains actionable after worker history is removed`() {
        val persisted = ReviewedBackupFailureReason.PUBLICATION_PENDING.name.encodeToByteArray()

        ReviewedBackupFailureReason.fromName(persisted.decodeToString()) shouldBe
            ReviewedBackupFailureReason.PUBLICATION_PENDING
        ReviewedBackupFailureReason.fromName(null) shouldBe null
        ReviewedBackupFailureReason.fromName("some-exception-with-private-content") shouldBe null
        ReviewedBackupFailureReason.fromName(ReviewedBackupFailureReason.INTERRUPTED.name) shouldBe
            ReviewedBackupFailureReason.INTERRUPTED
    }

    @Test
    fun `missing initial work becomes recoverable failure without cancelling the observer`() = runTest {
        val failure = runCatching { awaitRestoreWork<String>(100) { awaitCancellation() } }.exceptionOrNull()

        (failure is RestoreWorkUnavailableException) shouldBe true
        (failure is CancellationException) shouldBe false
    }

    @Test
    fun `an external cancellation remains cancellation rather than an interrupted import`() = runTest {
        val cancelled = CancellationException("Cancelled by the caller")
        val failure = runCatching { awaitRestoreWork<String> { throw cancelled } }.exceptionOrNull()

        failure shouldBe cancelled
    }

    @Test
    fun `work disappearing after its first observation becomes recoverable instead of waiting forever`() = runTest {
        var subscriptions = 0
        val observed = mutableListOf<String>()
        val states = flow<String?> {
            emit(if (subscriptions++ == 0) "RUNNING" else null)
            awaitCancellation()
        }
        val failure = runCatching {
            observeRestoreWork(states, { it == "DONE" }, observed::add)
        }.exceptionOrNull()

        (failure is RestoreWorkUnavailableException) shouldBe true
        observed shouldBe listOf("RUNNING")
        subscriptions shouldBe 2
    }

    @Test
    fun `an already finished work does not subscribe again and lose the terminal state to pruning`() = runTest {
        var subscriptions = 0
        val states = flow<String?> { emit(if (subscriptions++ == 0) "DONE" else null) }

        observeRestoreWork(states, { it == "DONE" }, {}) shouldBe "DONE"
        subscriptions shouldBe 1
    }

    @Test
    fun `withoutHistory strips manga and anime history while keeping chapters and episodes`() {
        val manga = BackupManga(
            17,
            "/manga",
            chapters = listOf(BackupChapter("/ch1", "Chapter 1", read = true)),
            history = listOf(BackupHistory("/ch1", lastRead = 1000L)),
        )
        val anime = BackupAnime(
            19,
            "/anime",
            episodes = listOf(BackupEpisode("/ep1", "Episode 1", seen = true)),
            history = listOf(BackupAnimeHistory("/ep1", lastRead = 2000L)),
        )
        val stripped = Backup(backupManga = listOf(manga), backupAnime = listOf(anime)).withoutHistory()

        stripped.backupManga.single().history shouldBe emptyList()
        stripped.backupManga.single().chapters shouldBe manga.chapters
        stripped.backupAnime.single().history shouldBe emptyList()
        stripped.backupAnime.single().episodes shouldBe anime.episodes
    }

    @Test
    fun `prepareRestoreIncognito preserves uninstalled public progress via registry and flags unresolved sources`() {
        val publicInstalled = BackupManga(
            source = 1L,
            url = "/pub-installed",
            title = "Public Installed",
            favorite = true,
            chapters = listOf(BackupChapter("/c1", "Ch 1", read = true, bookmark = true, lastPageRead = 5)),
            history = listOf(BackupHistory("/c1", lastRead = 100L)),
        )
        val publicUninstalled = BackupManga(
            source = 2L,
            url = "/pub-uninstalled",
            title = "Public Uninstalled",
            favorite = true,
            chapters = listOf(BackupChapter("/c2", "Ch 2", read = true, lastPageRead = 9)),
            history = listOf(BackupHistory("/c2", lastRead = 200L)),
        )
        val incognitoInstalled = BackupManga(
            source = 3L,
            url = "/inc-installed",
            title = "Incognito Installed",
            favorite = true,
            chapters = listOf(
                BackupChapter("/c3", "Ch 3", read = true, bookmark = true, lastPageRead = 12),
                BackupChapter("/c3-detached", "Detached", read = true, catalogAvailable = false),
            ),
            history = listOf(BackupHistory("/c3", lastRead = 300L)),
        )
        val unresolvedManga = BackupManga(
            source = 4L,
            url = "/unresolved",
            title = "Unresolved",
            favorite = true,
            chapters = listOf(BackupChapter("/c4", "Ch 4", read = true)),
            history = listOf(BackupHistory("/c4", lastRead = 400L)),
        )
        val localManga = BackupManga(
            source = 0L,
            url = "/local",
            title = "Local",
            favorite = true,
            chapters = listOf(BackupChapter("/c0", "Ch 0", read = true)),
            history = listOf(BackupHistory("/c0", lastRead = 500L)),
        )
        val incognitoUninstalledAnime = BackupAnime(
            source = 10L,
            url = "/anime-inc",
            title = "Anime Incognito",
            favorite = true,
            episodes = listOf(
                BackupEpisode("/e1", "Ep 1", seen = true, bookmark = true, fillermark = true, lastSecondSeen = 40),
            ),
            history = listOf(BackupAnimeHistory("/e1", lastRead = 600L)),
        )
        val backup = Backup(
            backupManga = listOf(publicInstalled, publicUninstalled, incognitoInstalled, unresolvedManga, localManga),
            backupSources = listOf(BackupSource("Unknown Source", 4L)),
            backupAnime = listOf(incognitoUninstalledAnime),
            backupAnimeSources = listOf(BackupAnimeSource("Secret Anime Source", 10L)),
        )

        val prepared = prepareRestoreIncognito(
            backup = backup,
            globalIncognito = false,
            privateMangaPackages = setOf("ext.secret.manga"),
            privateAnimePackages = setOf("ext.secret.anime"),
            installedMangaPackage = { sourceId ->
                when (sourceId) {
                    1L -> "ext.public.installed"
                    3L -> "ext.secret.manga"
                    else -> null
                }
            },
            installedAnimePackage = { null },
            registryMangaPackageBySource = mapOf(2L to "ext.public.uninstalled"),
            backupAnimeExtensionPackageBySource = mapOf(10L to "ext.secret.anime"),
            mangaExtensionNamesByPackage = mapOf("ext.secret.manga" to "Secret Manga"),
            animeExtensionNamesByPackage = mapOf("ext.secret.anime" to "Secret Anime"),
        )

        // Installed & registry-resolved public extensions and sourceId == 0 keep all progress/history.
        prepared.backup.backupManga.single { it.url == "/pub-installed" }.chapters.single().read shouldBe true
        prepared.backup.backupManga.single { it.url == "/pub-uninstalled" }.chapters.single().read shouldBe true
        prepared.backup.backupManga.single { it.url == "/pub-uninstalled" }.history.size shouldBe 1
        prepared.backup.backupManga.single { it.url == "/local" }.chapters.single().read shouldBe true

        // Incognito and genuinely unresolved sources omit progress/history while preserving title/favorite.
        val strippedManga = prepared.backup.backupManga.single { it.url == "/inc-installed" }
        strippedManga.favorite shouldBe true
        strippedManga.chapters.map { it.url } shouldBe listOf("/c3")
        strippedManga.chapters.single().read shouldBe false
        strippedManga.chapters.single().bookmark shouldBe false
        strippedManga.chapters.single().lastPageRead shouldBe 0L
        strippedManga.history shouldBe emptyList()

        val strippedUnresolved = prepared.backup.backupManga.single { it.url == "/unresolved" }
        strippedUnresolved.chapters.single().read shouldBe false
        strippedUnresolved.history shouldBe emptyList()

        val strippedAnime = prepared.backup.backupAnime.single()
        strippedAnime.episodes.single().seen shouldBe false
        strippedAnime.episodes.single().bookmark shouldBe false
        strippedAnime.episodes.single().fillermark shouldBe false
        strippedAnime.episodes.single().lastSecondSeen shouldBe 0L
        strippedAnime.history shouldBe emptyList()

        prepared.omittedProgressTitleCount shouldBe 2
        prepared.unresolvedSourceTitleCount shouldBe 1
        prepared.omittedExtensionNames shouldBe listOf("Secret Anime", "Secret Manga")
        prepared.unresolvedSourceNames shouldBe listOf("Unknown Source")
        prepared.globalIncognitoActive shouldBe false
        prepared.omittedMangaSources shouldBe setOf(3L, 4L)
        prepared.omittedAnimeSources shouldBe setOf(10L)
    }

    @Test
    fun `prepareRestoreIncognito omits all titles including local source under global incognito`() {
        val backup = Backup(
            backupManga = listOf(
                BackupManga(
                    source = 0L,
                    url = "/local",
                    title = "Local",
                    favorite = true,
                    chapters = listOf(BackupChapter("/c0", "Ch 0", read = true)),
                    history = listOf(BackupHistory("/c0", lastRead = 100L)),
                ),
            ),
        )
        val prepared = prepareRestoreIncognito(
            backup = backup,
            globalIncognito = true,
            privateMangaPackages = emptySet(),
            privateAnimePackages = emptySet(),
            installedMangaPackage = { null },
            installedAnimePackage = { null },
        )

        prepared.globalIncognitoActive shouldBe true
        prepared.omittedProgressTitleCount shouldBe 1
        prepared.unresolvedSourceTitleCount shouldBe 0
        prepared.omittedExtensionNames shouldBe emptyList()
        prepared.unresolvedSourceNames shouldBe emptyList()
        prepared.backup.backupManga.single().chapters.single().read shouldBe false
        prepared.backup.backupManga.single().history shouldBe emptyList()
        prepared.omittedMangaSources shouldBe setOf(0L)
    }

    @Test
    fun `reanchorSelfOriginatedPrivacyChange reanchors exact plus-two self-originated incognito writes only`() {
        val before = ContentPrivacyBoundary.generation
        val (selfOk, selfNext) = reanchorSelfOriginatedPrivacyChange(
            preferenceKey = SourcePreferences.INCOGNITO_MANGA_EXTENSIONS,
            currentExpectedGeneration = before,
        ) {
            ContentPrivacyBoundary.change { true }
        }
        selfOk shouldBe true
        selfNext shouldBe before + 2L

        val (unchangedOk, unchangedNext) = reanchorSelfOriginatedPrivacyChange(
            preferenceKey = SourcePreferences.INCOGNITO_ANIME_EXTENSIONS,
            currentExpectedGeneration = selfNext,
        ) {
            true
        }
        unchangedOk shouldBe true
        unchangedNext shouldBe selfNext

        val beforeConcurrent = ContentPrivacyBoundary.generation
        val (concurrentOk, concurrentNext) = reanchorSelfOriginatedPrivacyChange(
            preferenceKey = SourcePreferences.INCOGNITO_MANGA_EXTENSIONS,
            currentExpectedGeneration = beforeConcurrent,
        ) {
            ContentPrivacyBoundary.change {}
            ContentPrivacyBoundary.change {}
            true
        }
        concurrentOk shouldBe true
        concurrentNext shouldBe beforeConcurrent

        val beforeNonPrivacy = ContentPrivacyBoundary.generation
        val (_, nonPrivacyNext) = reanchorSelfOriginatedPrivacyChange(
            preferenceKey = "unrelated_pref",
            currentExpectedGeneration = beforeNonPrivacy,
        ) {
            ContentPrivacyBoundary.change { true }
        }
        nonPrivacyNext shouldBe beforeNonPrivacy

        // null -> emptySet() is a no-op in PreferenceRestorer, so a concurrent external +2 bump must not re-anchor.
        val noopIncoming = BackupPreference(
            SourcePreferences.INCOGNITO_MANGA_EXTENSIONS,
            StringSetPreferenceValue(emptySet()),
        )
        expectsSelfOriginatedPrivacyChange(
            preferenceKey = noopIncoming.key,
            currentPreference = null,
            incomingPreference = noopIncoming,
        ) shouldBe false
        val beforeNoop = ContentPrivacyBoundary.generation
        val (_, noopNext) = reanchorSelfOriginatedPrivacyChange(
            preferenceKey = noopIncoming.key,
            currentExpectedGeneration = beforeNoop,
            expectsPrivacyChange = expectsSelfOriginatedPrivacyChange(
                preferenceKey = noopIncoming.key,
                currentPreference = null,
                incomingPreference = noopIncoming,
            ),
        ) {
            ContentPrivacyBoundary.change { true }
        }
        noopNext shouldBe beforeNoop

        // If generation already drifted before action runs, do not re-anchor.
        val driftedBefore = ContentPrivacyBoundary.generation
        val (_, driftedNext) = reanchorSelfOriginatedPrivacyChange(
            preferenceKey = SourcePreferences.INCOGNITO_MANGA_EXTENSIONS,
            currentExpectedGeneration = driftedBefore - 2L,
            expectsPrivacyChange = true,
        ) {
            ContentPrivacyBoundary.change { true }
        }
        driftedNext shouldBe driftedBefore - 2L
    }

    @Test
    fun `BackupOptions effectiveOptions subordinates sourceSettings to privateSettings in cloud without mutation`() {
        val stored = BackupOptions(
            libraryEntries = false,
            categories = false,
            appSettings = false,
            extensionRepoSettings = false,
            customButton = false,
            sourceSettings = true,
            privateSettings = false,
            extensions = false,
        )

        stored.effectiveOptions(BackupDestination.DEVICE).sourceSettings shouldBe true
        stored.canCreate(BackupDestination.DEVICE) shouldBe true

        val cloudOff = stored.effectiveOptions(BackupDestination.CLOUD)
        cloudOff.sourceSettings shouldBe false
        cloudOff.privateSettings shouldBe false
        stored.canCreate(BackupDestination.CLOUD) shouldBe false
        // Switching back to DEVICE keeps stored selection intact.
        stored.sourceSettings shouldBe true
        stored.effectiveOptions(BackupDestination.DEVICE).sourceSettings shouldBe true

        val cloudPrivateOn = stored.copy(privateSettings = true)
        cloudPrivateOn.effectiveOptions(BackupDestination.CLOUD).sourceSettings shouldBe true
        cloudPrivateOn.canCreate(BackupDestination.CLOUD) shouldBe true
    }

    @Test
    fun `archivedRecoveryVolume and omission metadata survive job presentation serialization`() {
        val backup = Backup(backupManga = listOf(BackupManga(17, "/manga", "Manga")))
        val plan = ReviewedBackupPlan(
            isLegacy = false,
            entries = emptyList(),
            retainedChoices = emptyMap(),
            payload = backup,
            observations = emptyMap(),
            identity = ReviewedBackupIdentity("f".repeat(64), false, false),
            completed = emptySet(),
            providerGeneration = 1,
            privacyGeneration = 2,
            omittedProgressTitleCount = 4,
            omittedExtensionNames = listOf("Secret Ext"),
            globalIncognitoActive = true,
            unresolvedSourceNames = listOf("Missing Source"),
            unresolvedSourceTitleCount = 2,
            omittedMangaSources = setOf(17L),
        )
        val presentation = ReviewedBackupJobPresentation.from(
            plan = plan,
            choices = emptyMap(),
            contents = ReviewedBackupContents.from(backup),
            authorization = "auth",
            context = "ctx",
            archivedRecoveryVolume = true,
        )
        val decoded = json.decodeFromString<ReviewedBackupJobPresentation>(json.encodeToString(presentation))

        decoded.archivedRecoveryVolume shouldBe true
        decoded.plan?.omittedProgressTitleCount shouldBe 4
        decoded.plan?.omittedExtensionNames shouldBe listOf("Secret Ext")
        decoded.plan?.globalIncognitoActive shouldBe true
        decoded.plan?.unresolvedSourceNames shouldBe listOf("Missing Source")
        decoded.plan?.unresolvedSourceTitleCount shouldBe 2
        decoded.plan?.hasOmittedProgress shouldBe true

        val unresolvedOnly = ReviewedBackupPlan(
            isLegacy = false,
            entries = emptyList(),
            retainedChoices = emptyMap(),
            payload = backup,
            observations = emptyMap(),
            identity = ReviewedBackupIdentity("f".repeat(64), false, false),
            completed = emptySet(),
            providerGeneration = 1,
            privacyGeneration = 2,
            unresolvedSourceNames = listOf("Missing Source"),
            unresolvedSourceTitleCount = 1,
        )
        unresolvedOnly.omittedProgressTitleCount shouldBe 0
        unresolvedOnly.unresolvedSourceTitleCount shouldBe 1
        unresolvedOnly.hasOmittedProgress shouldBe true
    }
}
