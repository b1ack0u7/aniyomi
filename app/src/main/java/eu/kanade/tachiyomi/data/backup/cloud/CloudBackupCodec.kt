package eu.kanade.tachiyomi.data.backup.cloud

import aniyomi.domain.sync.causal.Stack
import eu.kanade.tachiyomi.data.backup.create.BackupOptions
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupAnime
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.BackupSourcePreferences
import eu.kanade.tachiyomi.data.backup.models.StringSetPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.isPortableBackupPreference
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupEntryId
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupSection
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import tachiyomi.core.common.preference.Preference
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.io.encoding.Base64

internal enum class CloudBackupKind {
    MANGA_ENTRY,
    MANGA_ITEM,
    MANGA_CATEGORY,
    MANGA_TRACKING,
    MANGA_ACTIVITY,
    ANIME_ENTRY,
    ANIME_ITEM,
    ANIME_CATEGORY,
    ANIME_TRACKING,
    ANIME_ACTIVITY,
    ANIME_SEASON,
    APP_SETTING,
    SOURCE_SETTING,
    EXTENSION_REPOSITORY,
    EXTENSION_STORE,
    CUSTOM_BUTTON,
    PRIVATE_SETTINGS,
    EXTENSION_APKS,
}

internal data class CloudBackupComponent(val kind: CloudBackupKind, val key: String, val payload: ByteArray)

@Serializable
internal data class CloudBackupComponentRef(val kind: CloudBackupKind, val key: String)

internal val CloudBackupComponent.ref: CloudBackupComponentRef get() = CloudBackupComponentRef(kind, key)

internal class CloudBackupCodec(
    private val parser: ProtoBuf,
    private val onEncodedComponent: ((CloudBackupKind, Int) -> Unit)? = null,
    private val supportsExtensionStore: Boolean = true,
    private val publicSourceSetting: (source: String, key: String) -> Boolean = { _, _ -> false },
) {
    fun kinds(options: BackupOptions): Set<CloudBackupKind> = with(options) {
        buildSet {
            if (libraryEntries) {
                add(CloudBackupKind.MANGA_ENTRY)
                add(CloudBackupKind.ANIME_ENTRY)
                add(CloudBackupKind.ANIME_SEASON)
                if (chapters) {
                    add(CloudBackupKind.MANGA_ITEM)
                    add(CloudBackupKind.ANIME_ITEM)
                }
                if (tracking) {
                    add(CloudBackupKind.MANGA_TRACKING)
                    add(CloudBackupKind.ANIME_TRACKING)
                }
                if (history) {
                    add(CloudBackupKind.MANGA_ACTIVITY)
                    add(CloudBackupKind.ANIME_ACTIVITY)
                }
            }
            if (categories) {
                add(CloudBackupKind.MANGA_CATEGORY)
                add(CloudBackupKind.ANIME_CATEGORY)
            }
            if (appSettings) add(CloudBackupKind.APP_SETTING)
            if (sourceSettings) add(CloudBackupKind.SOURCE_SETTING)
            if (extensionRepoSettings && supportsExtensionStore) add(CloudBackupKind.EXTENSION_STORE)
            if (customButton) add(CloudBackupKind.CUSTOM_BUTTON)
            if (privateSettings && (appSettings || sourceSettings)) add(CloudBackupKind.PRIVATE_SETTINGS)
            if (extensions) add(CloudBackupKind.EXTENSION_APKS)
        }
    }

    fun encode(backup: Backup, options: BackupOptions): List<CloudBackupComponent> =
        encodeSelected(backup, options)

    fun encodeSharedSettings(backup: Backup): List<CloudBackupComponent> {
        val shared = backup.forAutomaticSharedSettings().withSharedCategorySettings()
        val normalized = shared.copy(
            backupPreferences = shared.backupPreferences.map { preference ->
                val value = preference.value as? StringSetPreferenceValue
                val sorted = value?.let { StringSetPreferenceValue(it.value.toSortedSet()) }
                if (sorted == null) preference else preference.copy(value = sorted)
            },
        )
        val sharedKinds = if (supportsExtensionStore) {
            setOf(CloudBackupKind.APP_SETTING, CloudBackupKind.EXTENSION_STORE)
        } else {
            setOf(CloudBackupKind.APP_SETTING)
        }
        return components(
            normalized,
            sharedKinds,
        ).toList()
    }

    private fun encodeSelected(
        backup: Backup,
        options: BackupOptions,
        include: ((CloudBackupKind, String) -> Boolean)? = null,
    ): List<CloudBackupComponent> = components(
        backup.withoutDevicePlaybackSettings().withCloudCategorySettings(),
        kinds(options),
        include,
    ).toList()

    fun appSettingKey(key: String): String = stableKey("app", key)

    fun extensionStoreKey(stack: Stack, indexUrl: String): String =
        stableKey(if (stack == Stack.MANGA) "manga" else "anime", indexUrl)

    // The caller selects matching titles before capture. Metadata is still needed for category references.
    fun encodeRestored(
        backup: Backup,
        options: BackupOptions,
        accepted: Set<ReviewedBackupEntryId>,
    ): List<CloudBackupComponent> {
        val sections = accepted.groupBy { it.section }
        val mangaCategories = sections[ReviewedBackupSection.MANGA_CATEGORIES].orEmpty().map {
            stableKey(it.key)
        }.toSet()
        val animeCategories = sections[ReviewedBackupSection.ANIME_CATEGORIES].orEmpty().map {
            stableKey(it.key)
        }.toSet()
        val app = sections[ReviewedBackupSection.APP_SETTINGS].orEmpty().map { stableKey("app", it.key) }.toSet()
        val source = sections[ReviewedBackupSection.SOURCE_SETTINGS].orEmpty().map {
            stableKey(it.scope, it.key)
        }.toSet()
        val stores = (
            sections[ReviewedBackupSection.MANGA_EXTENSION_REPOS].orEmpty().map { stableKey("manga", it.key) } +
                sections[ReviewedBackupSection.ANIME_EXTENSION_REPOS].orEmpty().map { stableKey("anime", it.key) }
            ).toSet()
        val buttons = sections[ReviewedBackupSection.CUSTOM_BUTTONS].orEmpty().map { stableKey(it.key) }.toSet()
        val extensions = sections[ReviewedBackupSection.EXTENSIONS].orEmpty().map { stableKey(it.key) }.toSet()
        return encodeSelected(backup, options) { kind, key ->
            when (kind) {
                CloudBackupKind.MANGA_CATEGORY -> key in mangaCategories
                CloudBackupKind.ANIME_CATEGORY -> key in animeCategories
                CloudBackupKind.APP_SETTING -> key in app
                CloudBackupKind.SOURCE_SETTING -> key in source
                CloudBackupKind.PRIVATE_SETTINGS -> key in app || key in source
                CloudBackupKind.EXTENSION_STORE, CloudBackupKind.EXTENSION_REPOSITORY -> key in stores
                CloudBackupKind.CUSTOM_BUTTON -> key in buttons
                CloudBackupKind.EXTENSION_APKS -> key in extensions
                else -> true
            }
        }
    }

    private fun components(
        backup: Backup,
        kinds: Set<CloudBackupKind> = ALL_KINDS,
        include: ((CloudBackupKind, String) -> Boolean)? = null,
    ): Sequence<CloudBackupComponent> = sequence {
        fun selected(kind: CloudBackupKind, identity: Array<String>): Boolean =
            kind in kinds && (include == null || include(kind, stableKey(*identity)))

        val mangaOrders = if (CloudBackupKind.MANGA_ENTRY in
            kinds
        ) {
            categoryOrders(backup.backupCategories)
        } else {
            emptyMap()
        }
        val animeOrders = if (CloudBackupKind.ANIME_ENTRY in
            kinds
        ) {
            categoryOrders(backup.backupAnimeCategories)
        } else {
            emptyMap()
        }
        val animeIds = backup.backupAnime.takeIf {
            CloudBackupKind.ANIME_SEASON in kinds
        }.orEmpty().mapNotNull { title ->
            title.id?.let { it to stableLong("anime", title.source.toString(), title.url) }
        }.toMap()
        for (entry in backup.backupManga.takeIf { kinds.any { it in MANGA_KINDS } }.orEmpty()) {
            val identity = arrayOf(entry.source.toString(), entry.url)
            val stub = BackupManga(source = entry.source, url = entry.url, favorite = false)
            if (selected(CloudBackupKind.MANGA_ENTRY, identity)) {
                yield(
                    component(
                        CloudBackupKind.MANGA_ENTRY,
                        identity,
                        Backup(
                            backupManga = listOf(
                                entry.copy(
                                    chapters = emptyList(),
                                    tracking = emptyList(),
                                    history = emptyList(),
                                    categories = entry.categories.mapNotNull(mangaOrders::get).sorted(),
                                ),
                            ),
                        ),
                    ),
                )
            }
            for (chapter in entry.chapters.takeIf { CloudBackupKind.MANGA_ITEM in kinds }.orEmpty()) {
                if (selected(CloudBackupKind.MANGA_ITEM, identity + chapter.url)) {
                    yield(
                        component(
                            CloudBackupKind.MANGA_ITEM,
                            identity + chapter.url,
                            Backup(
                                backupManga = listOf(stub.copy(chapters = listOf(chapter))),
                            ),
                        ),
                    )
                }
            }
            for (track in entry.tracking.takeIf { CloudBackupKind.MANGA_TRACKING in kinds }.orEmpty()) {
                if (selected(CloudBackupKind.MANGA_TRACKING, identity + track.syncId.toString())) {
                    yield(
                        component(
                            CloudBackupKind.MANGA_TRACKING,
                            identity + track.syncId.toString(),
                            Backup(
                                backupManga = listOf(stub.copy(tracking = listOf(track))),
                            ),
                        ),
                    )
                }
            }
            for (history in entry.history.takeIf { CloudBackupKind.MANGA_ACTIVITY in kinds }.orEmpty()) {
                if (selected(CloudBackupKind.MANGA_ACTIVITY, identity + history.url)) {
                    yield(
                        component(
                            CloudBackupKind.MANGA_ACTIVITY,
                            identity + history.url,
                            Backup(
                                backupManga = listOf(stub.copy(history = listOf(history))),
                            ),
                        ),
                    )
                }
            }
        }
        for (entry in backup.backupAnime.takeIf { kinds.any { it in ANIME_KINDS } }.orEmpty()) {
            val identity = arrayOf(entry.source.toString(), entry.url)
            val stub = BackupAnime(source = entry.source, url = entry.url, favorite = false)
            if (selected(CloudBackupKind.ANIME_ENTRY, identity)) {
                yield(
                    component(
                        CloudBackupKind.ANIME_ENTRY,
                        identity,
                        Backup(
                            backupAnime = listOf(
                                entry.copy(
                                    episodes = emptyList(),
                                    tracking = emptyList(),
                                    history = emptyList(),
                                    categories = entry.categories.mapNotNull(animeOrders::get).sorted(),
                                    parentId = null,
                                    id = null,
                                    seasonFlags = stub.seasonFlags,
                                    seasonNumber = stub.seasonNumber,
                                    seasonSourceOrder = stub.seasonSourceOrder,
                                    fetchType = stub.fetchType,
                                ),
                            ),
                        ),
                    ),
                )
            }
            if (selected(CloudBackupKind.ANIME_SEASON, identity)) {
                yield(
                    component(
                        CloudBackupKind.ANIME_SEASON,
                        identity,
                        Backup(
                            backupAnime = listOf(
                                stub.copy(
                                    parentId = entry.parentId?.let(animeIds::get),
                                    id = stableLong("anime", *identity),
                                    seasonFlags = entry.seasonFlags,
                                    seasonNumber = entry.seasonNumber,
                                    seasonSourceOrder = entry.seasonSourceOrder,
                                    fetchType = entry.fetchType,
                                ),
                            ),
                        ),
                    ),
                )
            }
            for (episode in entry.episodes.takeIf { CloudBackupKind.ANIME_ITEM in kinds }.orEmpty()) {
                if (selected(CloudBackupKind.ANIME_ITEM, identity + episode.url)) {
                    yield(
                        component(
                            CloudBackupKind.ANIME_ITEM,
                            identity + episode.url,
                            Backup(
                                backupAnime = listOf(stub.copy(episodes = listOf(episode))),
                            ),
                        ),
                    )
                }
            }
            for (track in entry.tracking.takeIf { CloudBackupKind.ANIME_TRACKING in kinds }.orEmpty()) {
                if (selected(CloudBackupKind.ANIME_TRACKING, identity + track.syncId.toString())) {
                    yield(
                        component(
                            CloudBackupKind.ANIME_TRACKING,
                            identity + track.syncId.toString(),
                            Backup(
                                backupAnime = listOf(stub.copy(tracking = listOf(track))),
                            ),
                        ),
                    )
                }
            }
            for (history in entry.history.takeIf { CloudBackupKind.ANIME_ACTIVITY in kinds }.orEmpty()) {
                if (selected(CloudBackupKind.ANIME_ACTIVITY, identity + history.url)) {
                    yield(
                        component(
                            CloudBackupKind.ANIME_ACTIVITY,
                            identity + history.url,
                            Backup(
                                backupAnime = listOf(stub.copy(history = listOf(history))),
                            ),
                        ),
                    )
                }
            }
        }
        for (category in backup.backupCategories.takeIf { CloudBackupKind.MANGA_CATEGORY in kinds }.orEmpty()) {
            if (selected(CloudBackupKind.MANGA_CATEGORY, arrayOf(category.name))) {
                yield(
                    component(
                        CloudBackupKind.MANGA_CATEGORY,
                        arrayOf(category.name),
                        Backup(
                            backupCategories = listOf(stableCategory(category)),
                        ),
                    ),
                )
            }
        }
        for (category in backup.backupAnimeCategories.takeIf { CloudBackupKind.ANIME_CATEGORY in kinds }.orEmpty()) {
            if (selected(CloudBackupKind.ANIME_CATEGORY, arrayOf(category.name))) {
                yield(
                    component(
                        CloudBackupKind.ANIME_CATEGORY,
                        arrayOf(category.name),
                        Backup(
                            backupAnimeCategories = listOf(stableCategory(category)),
                        ),
                    ),
                )
            }
        }
        for (source in backup.backupSources.takeIf { CloudBackupKind.MANGA_ENTRY in kinds }.orEmpty()) {
            if (selected(CloudBackupKind.MANGA_ENTRY, arrayOf("source", source.sourceId.toString()))) {
                yield(
                    component(
                        CloudBackupKind.MANGA_ENTRY,
                        arrayOf("source", source.sourceId.toString()),
                        Backup(
                            backupSources = listOf(source),
                        ),
                    ),
                )
            }
        }
        for (source in backup.backupAnimeSources.takeIf { CloudBackupKind.ANIME_ENTRY in kinds }.orEmpty()) {
            if (selected(CloudBackupKind.ANIME_ENTRY, arrayOf("source", source.sourceId.toString()))) {
                yield(
                    component(
                        CloudBackupKind.ANIME_ENTRY,
                        arrayOf("source", source.sourceId.toString()),
                        Backup(
                            backupAnimeSources = listOf(source),
                        ),
                    ),
                )
            }
        }
        for (preference in backup.backupPreferences.takeIf {
            CloudBackupKind.APP_SETTING in kinds ||
                CloudBackupKind.PRIVATE_SETTINGS in kinds
        }.orEmpty().filter { isPortableBackupPreference(it.key) }) {
            val kind = if (Preference.isPrivate(preference.key)) {
                CloudBackupKind.PRIVATE_SETTINGS
            } else {
                CloudBackupKind.APP_SETTING
            }
            if (selected(kind, arrayOf("app", preference.key))) {
                yield(component(kind, arrayOf("app", preference.key), Backup(backupPreferences = listOf(preference))))
            }
        }
        for (source in backup.backupSourcePreferences.takeIf {
            CloudBackupKind.SOURCE_SETTING in kinds ||
                CloudBackupKind.PRIVATE_SETTINGS in kinds
        }.orEmpty()) {
            require(SOURCE_SCOPE.matches(source.sourceKey))
            for (preference in source.prefs.filter { isPortableBackupPreference(it.key) }) {
                val kind = if (sourcePreferenceIsPublic(source.sourceKey, preference)) {
                    CloudBackupKind.SOURCE_SETTING
                } else {
                    CloudBackupKind.PRIVATE_SETTINGS
                }
                if (selected(kind, arrayOf(source.sourceKey, preference.key))) {
                    val settings = BackupSourcePreferences(source.sourceKey, listOf(preference))
                    yield(
                        component(
                            kind,
                            arrayOf(source.sourceKey, preference.key),
                            Backup(
                                backupSourcePreferences = listOf(settings),
                            ),
                        ),
                    )
                }
            }
        }
        for (rawStore in backup.backupMangaExtensionRepo.takeIf {
            CloudBackupKind.EXTENSION_STORE in kinds
        }.orEmpty()) {
            val store = rawStore.normalized()
            if (selected(CloudBackupKind.EXTENSION_STORE, arrayOf("manga", store.indexUrl))) {
                yield(
                    component(
                        CloudBackupKind.EXTENSION_STORE,
                        arrayOf("manga", store.indexUrl),
                        Backup(
                            backupMangaExtensionRepo = listOf(store),
                        ),
                    ),
                )
            }
        }
        for (rawStore in backup.backupAnimeExtensionRepo.takeIf {
            CloudBackupKind.EXTENSION_STORE in kinds
        }.orEmpty()) {
            val store = rawStore.normalized()
            if (selected(CloudBackupKind.EXTENSION_STORE, arrayOf("anime", store.indexUrl))) {
                yield(
                    component(
                        CloudBackupKind.EXTENSION_STORE,
                        arrayOf("anime", store.indexUrl),
                        Backup(
                            backupAnimeExtensionRepo = listOf(store),
                        ),
                    ),
                )
            }
        }
        for (repository in backup.backupMangaExtensionRepo.takeIf {
            CloudBackupKind.EXTENSION_REPOSITORY in kinds
        }.orEmpty()) {
            if (selected(CloudBackupKind.EXTENSION_REPOSITORY, arrayOf("manga", repository.indexUrl))) {
                yield(
                    component(
                        CloudBackupKind.EXTENSION_REPOSITORY,
                        arrayOf("manga", repository.indexUrl),
                        Backup(
                            backupMangaExtensionRepo = listOf(repository),
                        ),
                    ),
                )
            }
        }
        for (repository in backup.backupAnimeExtensionRepo.takeIf {
            CloudBackupKind.EXTENSION_REPOSITORY in kinds
        }.orEmpty()) {
            if (selected(CloudBackupKind.EXTENSION_REPOSITORY, arrayOf("anime", repository.indexUrl))) {
                yield(
                    component(
                        CloudBackupKind.EXTENSION_REPOSITORY,
                        arrayOf("anime", repository.indexUrl),
                        Backup(
                            backupAnimeExtensionRepo = listOf(repository),
                        ),
                    ),
                )
            }
        }
        for (button in backup.backupCustomButton.takeIf { CloudBackupKind.CUSTOM_BUTTON in kinds }.orEmpty()) {
            if (selected(CloudBackupKind.CUSTOM_BUTTON, arrayOf(button.name))) {
                yield(
                    component(
                        CloudBackupKind.CUSTOM_BUTTON,
                        arrayOf(button.name),
                        Backup(
                            backupCustomButton = listOf(button),
                        ),
                    ),
                )
            }
        }
        for (extension in backup.backupExtensions.takeIf { CloudBackupKind.EXTENSION_APKS in kinds }.orEmpty()) {
            if (selected(CloudBackupKind.EXTENSION_APKS, arrayOf(extension.pkgName))) {
                yield(
                    component(
                        CloudBackupKind.EXTENSION_APKS,
                        arrayOf(extension.pkgName),
                        Backup(
                            backupExtensions = listOf(extension),
                        ),
                    ),
                )
            }
        }
    }

    private fun sourcePreferenceIsPublic(source: String, preference: BackupPreference): Boolean =
        !Preference.isPrivate(preference.key) && publicSourceSetting(source, preference.key)

    fun decode(components: Sequence<CloudBackupComponent>): Backup {
        val model = CloudBackupAssembly()
        val seen = mutableSetOf<Pair<CloudBackupKind, String>>()
        for (component in components) {
            require(seen.add(component.kind to component.key))
            decodeInto(component, model)
        }
        return model.backup()
    }

    fun label(component: CloudBackupComponent): String {
        val part = parser.decodeFromByteArray(Backup.serializer(), component.payload)
        val manga = part.backupManga.singleOrNull()
        val anime = part.backupAnime.singleOrNull()
        return sequenceOf(
            manga?.chapters?.singleOrNull()?.name,
            anime?.episodes?.singleOrNull()?.name,
            manga?.history?.singleOrNull()?.chapter?.name,
            anime?.history?.singleOrNull()?.episode?.name,
            manga?.title,
            anime?.title,
            part.backupCategories.singleOrNull()?.name,
            part.backupAnimeCategories.singleOrNull()?.name,
            part.backupPreferences.singleOrNull()?.key,
            part.backupSourcePreferences.singleOrNull()?.prefs?.singleOrNull()?.key,
            part.backupMangaExtensionRepo.singleOrNull()?.name,
            part.backupAnimeExtensionRepo.singleOrNull()?.name,
            part.backupCustomButton.singleOrNull()?.name,
            part.backupExtensions.singleOrNull()?.pkgName,
            manga?.url,
            anime?.url,
        ).filterNotNull().firstOrNull { it.isNotBlank() }.orEmpty()
    }

    fun decodeInto(component: CloudBackupComponent, target: CloudBackupAssembly) {
        val section = parser.decodeFromByteArray(Backup.serializer(), component.payload)
        require(!section.isLegacy)
        require(validates(section, component))
        val cleaned = section.withoutDevicePlaybackSettings()
        val normalized = if (
            component.kind == CloudBackupKind.EXTENSION_STORE ||
            component.kind == CloudBackupKind.EXTENSION_REPOSITORY
        ) {
            cleaned.copy(
                backupMangaExtensionRepo = cleaned.backupMangaExtensionRepo.map { it.normalized() },
                backupAnimeExtensionRepo = cleaned.backupAnimeExtensionRepo.map { it.normalized() },
            )
        } else {
            cleaned
        }
        target.add(component.kind, normalized)
    }

    private fun validates(section: Backup, input: CloudBackupComponent): Boolean {
        // A section is always one canonical protobuf value. Validate shape, identity and classification together.
        val adapted = when (input.kind) {
            CloudBackupKind.MANGA_ITEM, CloudBackupKind.MANGA_TRACKING, CloudBackupKind.MANGA_ACTIVITY -> {
                components(section).singleOrNull { it.kind == input.kind }
            }
            CloudBackupKind.ANIME_ITEM, CloudBackupKind.ANIME_TRACKING, CloudBackupKind.ANIME_ACTIVITY -> {
                components(section).singleOrNull { it.kind == input.kind }
            }
            CloudBackupKind.MANGA_ENTRY, CloudBackupKind.ANIME_ENTRY, CloudBackupKind.ANIME_SEASON,
            CloudBackupKind.MANGA_CATEGORY, CloudBackupKind.ANIME_CATEGORY,
            -> return modelSectionKey(section, input.kind) == input.key
            CloudBackupKind.EXTENSION_STORE -> {
                components(section, setOf(CloudBackupKind.EXTENSION_STORE)).singleOrNull()
            }
            CloudBackupKind.EXTENSION_REPOSITORY -> {
                components(section, setOf(CloudBackupKind.EXTENSION_REPOSITORY)).singleOrNull()
            }
            else -> components(section).singleOrNull()
        }
        return adapted?.key == input.key && adapted.kind == input.kind && adapted.payload.contentEquals(input.payload)
    }

    private fun modelSectionKey(section: Backup, kind: CloudBackupKind): String? {
        val manga = section.backupManga.singleOrNull()
        val anime = section.backupAnime.singleOrNull()
        val payload = when (kind) {
            CloudBackupKind.MANGA_ENTRY -> {
                if (manga == null) {
                    val source = section.backupSources.singleOrNull() ?: return null
                    component(
                        kind,
                        arrayOf("source", source.sourceId.toString()),
                        Backup(backupSources = listOf(source)),
                    )
                } else {
                    val entry = manga.copy(chapters = emptyList(), tracking = emptyList(), history = emptyList())
                    component(kind, arrayOf(entry.source.toString(), entry.url), Backup(backupManga = listOf(entry)))
                }
            }
            CloudBackupKind.ANIME_ENTRY -> {
                if (anime == null) {
                    val source = section.backupAnimeSources.singleOrNull() ?: return null
                    component(
                        kind,
                        arrayOf("source", source.sourceId.toString()),
                        Backup(backupAnimeSources = listOf(source)),
                    )
                } else {
                    val defaults = BackupAnime(anime.source, anime.url)
                    val entry = anime.copy(
                        episodes = emptyList(),
                        tracking = emptyList(),
                        history = emptyList(),
                        id = null,
                        parentId = null,
                        fetchType = defaults.fetchType,
                        seasonFlags = defaults.seasonFlags,
                        seasonNumber = defaults.seasonNumber,
                        seasonSourceOrder = defaults.seasonSourceOrder,
                    )
                    component(kind, arrayOf(entry.source.toString(), entry.url), Backup(backupAnime = listOf(entry)))
                }
            }
            CloudBackupKind.ANIME_SEASON -> {
                if (anime == null) return null
                val identity = arrayOf(anime.source.toString(), anime.url)
                val season = BackupAnime(anime.source, anime.url, favorite = false).copy(
                    id = stableLong("anime", *identity),
                    parentId = anime.parentId,
                    seasonFlags = anime.seasonFlags,
                    seasonNumber = anime.seasonNumber,
                    seasonSourceOrder = anime.seasonSourceOrder,
                    fetchType = anime.fetchType,
                )
                component(kind, identity, Backup(backupAnime = listOf(season)))
            }
            else -> components(section).singleOrNull()?.takeIf { it.kind == kind } ?: return null
        }
        return payload.key.takeIf {
            payload.payload.contentEquals(parser.encodeToByteArray(Backup.serializer(), section))
        }
    }

    private fun stableCategory(category: BackupCategory) = BackupCategory(
        category.name,
        category.order,
        stableCategoryId(category.name).toLong(),
        category.flags,
        category.hidden,
    )

    private fun categoryOrders(categories: List<BackupCategory>) =
        categories.groupBy { it.order }.mapNotNull { (order, candidates) ->
            candidates.singleOrNull()?.let { order to stableCategoryId(it.name).toLong() }
        }.toMap()

    private fun component(kind: CloudBackupKind, identity: Array<String>, model: Backup): CloudBackupComponent {
        val payload = parser.encodeToByteArray(Backup.serializer(), model.copy(isLegacy = false))
        onEncodedComponent?.invoke(kind, payload.size)
        return CloudBackupComponent(kind, stableKey(*identity), payload)
    }

    companion object {
        private val ALL_KINDS = CloudBackupKind.entries.toSet()
        private val MANGA_KINDS = setOf(
            CloudBackupKind.MANGA_ENTRY,
            CloudBackupKind.MANGA_ITEM,
            CloudBackupKind.MANGA_TRACKING,
            CloudBackupKind.MANGA_ACTIVITY,
        )
        private val ANIME_KINDS = setOf(
            CloudBackupKind.ANIME_ENTRY,
            CloudBackupKind.ANIME_SEASON,
            CloudBackupKind.ANIME_ITEM,
            CloudBackupKind.ANIME_TRACKING,
            CloudBackupKind.ANIME_ACTIVITY,
        )
        private val SOURCE_SCOPE = Regex("source_-?[0-9]+")

        private fun stableLong(vararg identity: String): Long =
            ByteBuffer.wrap(identityHash(*identity)).getLong() and Long.MAX_VALUE

        private fun stableKey(vararg identity: String): String = "c." + Base64.UrlSafe.encode(identityHash(*identity))
            .trimEnd('=')

        private fun identityHash(vararg identity: String): ByteArray {
            val hash = MessageDigest.getInstance("SHA-256")
            for (part in identity) {
                val bytes = part.encodeToByteArray()
                hash.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes.size).array())
                hash.update(bytes)
            }
            return hash.digest()
        }
    }
}
