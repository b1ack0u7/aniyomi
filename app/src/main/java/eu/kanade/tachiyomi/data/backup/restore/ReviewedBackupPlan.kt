package eu.kanade.tachiyomi.data.backup.restore

import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupAnime
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupCustomButtons
import eu.kanade.tachiyomi.data.backup.models.BackupExtensionStore
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.IntPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.StringSetPreferenceValue
import eu.kanade.tachiyomi.data.backup.restore.restorers.ExtensionRestoreOutcome
import eu.kanade.tachiyomi.data.backup.restore.restorers.ExtensionRestoreState
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.Transient
import kotlinx.serialization.protobuf.ProtoBuf
import okio.Buffer
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.library.service.LibraryPreferences
import java.security.MessageDigest

@Serializable
enum class ReviewedBackupSection {
    MANGA,
    ANIME,
    MANGA_CATEGORIES,
    ANIME_CATEGORIES,
    APP_SETTINGS,
    SOURCE_SETTINGS,
    MANGA_EXTENSION_REPOS,
    ANIME_EXTENSION_REPOS,
    CUSTOM_BUTTONS,
    EXTENSIONS,
}

@Serializable
enum class ReviewedBackupChoice { KEEP_DEVICE, USE_BACKUP, SKIP }

@Serializable
enum class ReviewedBackupKind { ADDITION, CONFLICT }

@ConsistentCopyVisibility
@Serializable
data class ReviewedBackupEntryId internal constructor(
    val section: ReviewedBackupSection,
    internal val scope: String,
    internal val key: String,
)

@Serializable
data class ReviewedBackupEntry(
    val id: ReviewedBackupEntryId,
    val label: String,
    val kind: ReviewedBackupKind,
) {
    val section: ReviewedBackupSection get() = id.section
}

@Serializable
class ReviewedBackupPlan internal constructor(
    val isLegacy: Boolean,
    val entries: List<ReviewedBackupEntry>,
    val retainedChoices: Map<ReviewedBackupEntryId, ReviewedBackupChoice>,
    @Transient internal val payload: Backup = Backup(),
    internal val observations: Map<ReviewedBackupEntryId, String?>,
    internal val identity: ReviewedBackupIdentity,
    internal val completed: Set<String>,
    internal val providerGeneration: Long,
    internal val privacyGeneration: Long,
    internal val excludedAnimeParentIds: Set<Long> = emptySet(),
    internal val includeOutsideLibrary: Boolean = true,
    val publicationPending: Boolean = false,
    @Transient val comparisons: Map<ReviewedBackupEntryId, ReviewedBackupComparison> = emptyMap(),
    val omittedProgressTitleCount: Int = 0,
    val omittedExtensionNames: List<String> = emptyList(),
    val globalIncognitoActive: Boolean = false,
    val unresolvedSourceNames: List<String> = emptyList(),
    val unresolvedSourceTitleCount: Int = 0,
    internal val omittedMangaSources: Set<Long> = emptySet(),
    internal val omittedAnimeSources: Set<Long> = emptySet(),
) {
    val hasOmittedProgress: Boolean
        get() = omittedProgressTitleCount > 0 ||
            unresolvedSourceTitleCount > 0 ||
            unresolvedSourceNames.isNotEmpty()

    internal fun withPayload(payload: Backup) = ReviewedBackupPlan(
        isLegacy,
        entries,
        retainedChoices,
        payload,
        observations,
        identity,
        completed,
        providerGeneration,
        privacyGeneration,
        excludedAnimeParentIds,
        includeOutsideLibrary,
        publicationPending,
        comparisons,
        omittedProgressTitleCount,
        omittedExtensionNames,
        globalIncognitoActive,
        unresolvedSourceNames,
        unresolvedSourceTitleCount,
        omittedMangaSources,
        omittedAnimeSources,
    )
}

internal fun Backup.libraryEntriesOnly(): Pair<Backup, Set<Long>> {
    val anime = backupAnime.filter { it.favorite }
    val referencedParents = anime.mapNotNullTo(hashSetOf()) { it.parentId }
    val excludedParents = backupAnime
        .filterNot { it.favorite }
        .mapNotNullTo(hashSetOf()) { it.id?.takeIf(referencedParents::contains) }
    return copy(backupAnime = anime, backupManga = backupManga.filter { it.favorite }) to excludedParents
}

sealed interface ReviewedBackupResult {
    @Serializable
    data class Applied(
        val applied: Int,
        val failed: Int,
        val accepted: Set<ReviewedBackupEntryId> = emptySet(),
        val skipped: Int? = null,
        val incidents: Set<ReviewedBackupEntryId> = emptySet(),
        val syncPending: Boolean = false,
        val preserved: Set<ReviewedBackupEntryId> = emptySet(),
        val localRestoreComplete: Boolean = false,
        val extensions: Map<String, ExtensionRestoreOutcome> = emptyMap(),
    ) : ReviewedBackupResult {
        val canFinishOnboarding: Boolean
            get() = localRestoreComplete ||
                failed == 0 &&
                (
                    applied > 0 ||
                        preserved.isNotEmpty() ||
                        skipped == 0 &&
                        extensions.values.none { it.state == ExtensionRestoreState.INSTALLATION_REQUESTED }
                    )
    }
    data class ReviewChanged(val plan: ReviewedBackupPlan) : ReviewedBackupResult
}

internal fun localRestoreCompleted(
    accepted: Set<ReviewedBackupEntryId>,
    incidents: Set<ReviewedBackupEntryId>,
): Boolean = accepted.any { it.section == ReviewedBackupSection.MANGA || it.section == ReviewedBackupSection.ANIME } &&
    incidents.none { it.section != ReviewedBackupSection.EXTENSIONS }

internal class ReviewedBackupPlanner(private val parser: ProtoBuf) {
    fun fingerprints(backup: Backup): Map<ReviewedBackupEntryId, String> =
        index(backup).mapValues { it.value.fingerprint }

    fun review(local: Backup, incoming: Backup): Pair<List<ReviewedBackupEntry>, Map<ReviewedBackupEntryId, String?>> {
        val current = index(local)
        val entries = mutableListOf<ReviewedBackupEntry>()
        val observations = linkedMapOf<ReviewedBackupEntryId, String?>()
        for ((id, remote) in index(incoming)) {
            val device = current[id]?.fingerprint
            observations[id] = device
            if (device != remote.fingerprint) {
                val kind = if (device == null) ReviewedBackupKind.ADDITION else ReviewedBackupKind.CONFLICT
                entries += ReviewedBackupEntry(id, remote.label, kind)
            }
        }
        return entries to observations
    }

    private fun index(backup: Backup): Map<ReviewedBackupEntryId, ObservedEntry> = buildMap {
        fun <T> add(
            id: ReviewedBackupEntryId,
            label: String,
            serializer: SerializationStrategy<T>,
            normalized: T,
        ) {
            val bytes = parser.encodeToByteArray(serializer, normalized)
            observe(id, label, bytes)
        }

        val mangaOrders = backup.backupCategories.uniqueCategoryNames()
        val animeOrders = backup.backupAnimeCategories.uniqueCategoryNames()
        val parents = backup.backupAnime.filter { it.id != null }.groupBy { it.id }
        backup.backupManga.forEach { title ->
            add(title.reviewId(), title.title, BackupManga.serializer(), title.normalized())
            val categoryNames = title.categories.mapNotNull(mangaOrders::get).distinct().sorted()
            observe(title.reviewId(), title.title, encodeParts(categoryNames))
        }
        backup.backupAnime.forEach { title ->
            add(title.reviewId(), title.title, BackupAnime.serializer(), title.normalized())
            val categoryNames = title.categories.mapNotNull(animeOrders::get).distinct().sorted()
            val parent = parents[title.parentId]?.singleOrNull()?.reviewId()
            observe(title.reviewId(), title.title, encodeParts(categoryNames))
            val parentIdentity = parent?.let { listOf(it.scope, it.key) }.orEmpty()
            observe(title.reviewId(), title.title, encodeParts(parentIdentity))
        }

        fun addCategories(section: ReviewedBackupSection, categories: List<BackupCategory>) {
            categories.forEach {
                val normalized = BackupCategory(it.name, flags = it.flags, hidden = it.hidden ?: false)
                add(section.id(it.name), it.name, BackupCategory.serializer(), normalized)
            }
        }
        addCategories(ReviewedBackupSection.MANGA_CATEGORIES, backup.backupCategories)
        addCategories(ReviewedBackupSection.ANIME_CATEGORIES, backup.backupAnimeCategories)

        val mangaCategoryPreferences =
            LibraryPreferences.mangaCategoryPreferenceKeys + DownloadPreferences.mangaCategoryPreferenceKeys
        val animeCategoryPreferences =
            LibraryPreferences.animeCategoryPreferenceKeys + DownloadPreferences.animeCategoryPreferenceKeys
        val mangaIds = backup.backupCategories.uniqueNamesById()
        val animeIds = backup.backupAnimeCategories.uniqueNamesById()
        backup.backupPreferences.forEach {
            val id = ReviewedBackupSection.APP_SETTINGS.id(it.key)
            val categoryNames = when (it.key) {
                in mangaCategoryPreferences -> mangaIds
                in animeCategoryPreferences -> animeIds
                else -> null
            }
            if (categoryNames == null) {
                add(id, it.key, BackupPreference.serializer(), it.normalized())
            } else {
                observe(id, it.key, it.encodeCategorySelection(categoryNames))
            }
        }
        backup.backupSourcePreferences.forEach { source ->
            source.prefs.forEach {
                val id = ReviewedBackupSection.SOURCE_SETTINGS.id(it.key, source.sourceKey)
                add(id, it.key, BackupPreference.serializer(), it.normalized())
            }
        }
        backup.backupMangaExtensionRepo.forEach {
            val normalized = it.normalized()
            val id = ReviewedBackupSection.MANGA_EXTENSION_REPOS.id(normalized.indexUrl)
            add(id, normalized.name, BackupExtensionStore.serializer(), normalized)
        }
        backup.backupAnimeExtensionRepo.forEach {
            val normalized = it.normalized()
            val id = ReviewedBackupSection.ANIME_EXTENSION_REPOS.id(normalized.indexUrl)
            add(id, normalized.name, BackupExtensionStore.serializer(), normalized)
        }
        backup.backupCustomButton.forEach {
            add(
                ReviewedBackupSection.CUSTOM_BUTTONS.id(it.name),
                it.name,
                BackupCustomButtons.serializer(),
                BackupCustomButtons(
                    it.name,
                    it.isFavorite,
                    0L,
                    it.content,
                    it.longPressContent,
                    it.onStartup,
                ),
            )
        }
        backup.backupExtensions.forEach {
            observe(ReviewedBackupSection.EXTENSIONS.id(it.pkgName), it.pkgName, it.apk)
        }
    }

    private fun MutableMap<ReviewedBackupEntryId, ObservedEntry>.observe(
        id: ReviewedBackupEntryId,
        label: String,
        bytes: ByteArray,
    ) {
        val digest = MessageDigest.getInstance("SHA-256")
        get(id)?.fingerprint?.let { digest.update(it.encodeToByteArray()) }
        val fingerprint = digest.digest(bytes).toHexString()
        put(id, ObservedEntry(label.ifBlank { id.key }, fingerprint))
    }

    private fun encodeParts(parts: List<String>): ByteArray = Buffer().apply {
        parts.forEach {
            val bytes = it.encodeToByteArray()
            writeInt(bytes.size)
            write(bytes)
        }
    }.readByteArray()

    private fun List<BackupCategory>.uniqueCategoryNames() =
        groupBy { it.order }.mapValues { (_, matches) -> matches.singleOrNull()?.name }

    private fun BackupManga.normalized() = copy(
        viewer = 0,
        viewer_flags = viewer_flags ?: viewer,
        lastModifiedAt = 0,
        favoriteModifiedAt = null,
        version = 0,
        categories = emptyList(),
        chapters = chapters.sortedBy { it.url }.map { it.copy(lastModifiedAt = 0, version = 0, dateFetch = 0) },
        tracking = tracking.sortedBy { it.syncId },
        excludedScanlators = excludedScanlators.sorted(),
        history = history.sortedBy { it.url }.map { it.copy(chapter = null) },
    )

    private fun BackupAnime.normalized() = copy(
        lastModifiedAt = 0,
        favoriteModifiedAt = null,
        version = 0,
        id = null,
        parentId = null,
        categories = emptyList(),
        episodes = episodes.sortedBy { it.url }.map { it.copy(lastModifiedAt = 0, version = 0, dateFetch = 0) },
        tracking = tracking.sortedBy { it.syncId },
        history = history.sortedBy { it.url }.map { it.copy(episode = null, readDuration = 0) },
    )

    private fun List<BackupCategory>.uniqueNamesById(): Map<String, String?> =
        groupBy { it.id.toString() }.mapValues { (_, categories) -> categories.singleOrNull()?.name }

    private fun BackupPreference.encodeCategorySelection(categoryNames: Map<String, String?>): ByteArray {
        fun identify(id: String): String = when (id) {
            Category.UNCATEGORIZED_ID.toString() -> "uncategorized"
            "-1" -> "default"
            else -> categoryNames[id]?.let { "name:$it" } ?: "unresolved:$id"
        }
        val parts = when (val selection = value) {
            is IntPreferenceValue -> listOf("single", identify(selection.value.toString()))
            is StringSetPreferenceValue -> listOf("multiple") + selection.value.map(::identify).sorted()
            else -> return parser.encodeToByteArray(BackupPreference.serializer(), normalized())
        }
        return encodeParts(parts)
    }

    private fun BackupPreference.normalized(): BackupPreference {
        val set = value as? StringSetPreferenceValue ?: return this
        return copy(value = StringSetPreferenceValue(set.value.toSortedSet()))
    }

    private data class ObservedEntry(val label: String, val fingerprint: String)
}

internal fun ReviewedBackupSection.id(key: String, scope: String = "") = ReviewedBackupEntryId(this, scope, key)
internal fun BackupManga.reviewId() = ReviewedBackupSection.MANGA.id(url, source.toString())
internal fun BackupAnime.reviewId() = ReviewedBackupSection.ANIME.id(url, source.toString())
