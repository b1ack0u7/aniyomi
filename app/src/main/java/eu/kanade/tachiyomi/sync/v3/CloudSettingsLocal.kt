package eu.kanade.tachiyomi.sync.v3

import android.content.Context
import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.domain.sync.LocalCategoryReferences
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupCodec
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupComponent
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupComponentRef
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupKind
import eu.kanade.tachiyomi.data.backup.cloud.SharedSettingsPolicy
import eu.kanade.tachiyomi.data.backup.cloud.localizeCloudSetting
import eu.kanade.tachiyomi.data.backup.cloud.ref
import eu.kanade.tachiyomi.data.backup.create.BackupCreator
import eu.kanade.tachiyomi.data.backup.create.BackupOptions
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupExtensionStore
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.BooleanPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.FloatPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.IntPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.LongPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.PreferenceValue
import eu.kanade.tachiyomi.data.backup.models.StringPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.StringSetPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.backupCategoryMapper
import eu.kanade.tachiyomi.data.backup.models.backupExtensionStoreMapper
import eu.kanade.tachiyomi.data.backup.models.isPortableBackupPreference
import eu.kanade.tachiyomi.data.backup.restore.restorers.PreferenceRestorer
import mihon.domain.extensionstore.anime.interactor.GetAnimeExtensionStore
import mihon.domain.extensionstore.manga.interactor.GetMangaExtensionStore
import mihon.domain.extensionstore.model.ExtensionStore
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import tachiyomi.core.common.preference.CategoryPreferenceWitness
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.data.handlers.anime.AnimeDatabaseHandler
import tachiyomi.data.handlers.manga.MangaDatabaseHandler
import tachiyomi.domain.category.anime.interactor.GetAnimeCategories
import tachiyomi.domain.category.manga.interactor.GetMangaCategories
import tachiyomi.domain.category.model.Category
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

internal class CloudSettingsLocal(
    context: Context,
    private val codec: CloudBackupCodec,
    private val manga: MangaDatabaseHandler = Injekt.get(),
    private val anime: AnimeDatabaseHandler = Injekt.get(),
    private val preferenceStore: PreferenceStore = Injekt.get(),
    private val getMangaCategories: GetMangaCategories = Injekt.get(),
    private val getAnimeCategories: GetAnimeCategories = Injekt.get(),
    private val getMangaExtensionStore: GetMangaExtensionStore = Injekt.get(),
    private val getAnimeExtensionStore: GetAnimeExtensionStore = Injekt.get(),
    private val creator: BackupCreator = BackupCreator(context, isAutoBackup = false),
    private val preferences: PreferenceRestorer = PreferenceRestorer(context),
) {

    internal inner class ComponentCaptureSnapshot(
        val preferences: Map<String, Any?>,
    ) {
        private var cachedMangaCategories: List<BackupCategory>? = null
        private var cachedAnimeCategories: List<BackupCategory>? = null
        private var cachedMangaStores: List<ExtensionStore>? = null
        private var cachedAnimeStores: List<ExtensionStore>? = null

        suspend fun mangaCategories(): List<BackupCategory> = cachedMangaCategories
            ?: getMangaCategories.await().filterNot(Category::isSystemCategory).map(backupCategoryMapper)
                .also { cachedMangaCategories = it }

        suspend fun animeCategories(): List<BackupCategory> = cachedAnimeCategories
            ?: getAnimeCategories.await().filterNot(Category::isSystemCategory).map(backupCategoryMapper)
                .also { cachedAnimeCategories = it }

        suspend fun mangaStores(): List<ExtensionStore> = cachedMangaStores
            ?: getMangaExtensionStore.getAll().also { cachedMangaStores = it }

        suspend fun animeStores(): List<ExtensionStore> = cachedAnimeStores
            ?: getAnimeExtensionStore.getAll().also { cachedAnimeStores = it }
    }

    fun snapshotForCapture(): ComponentCaptureSnapshot = ComponentCaptureSnapshot(preferenceStore.getAll())

    fun captureIncognitoExtensionsSnapshot(): Backup {
        val all = preferenceStore.getAll()
        val prefs = listOf(
            SourcePreferences.INCOGNITO_ANIME_EXTENSIONS,
            SourcePreferences.INCOGNITO_MANGA_EXTENSIONS,
        ).mapNotNull { key ->
            val value = toPreferenceValue(all[key]) ?: return@mapNotNull null
            BackupPreference(key, value)
        }
        return Backup(backupPreferences = prefs)
    }

    suspend fun capture(): Backup = creator.captureForCloud(OPTIONS)

    fun encode(backup: Backup): List<CloudBackupComponent> = codec.encodeSharedSettings(backup)

    suspend fun captureComponent(
        ref: CloudBackupComponentRef,
        expectedPreferenceKey: String? = null,
        expectedStore: Pair<Stack, String>? = null,
        snapshot: ComponentCaptureSnapshot? = null,
    ): CloudBackupComponent? = when (ref.kind) {
        CloudBackupKind.APP_SETTING -> {
            val all = snapshot?.preferences ?: preferenceStore.getAll()
            val key = expectedPreferenceKey ?: all.keys.firstOrNull { candidate ->
                !Preference.isAppState(candidate) &&
                    isPortableBackupPreference(candidate) &&
                    SharedSettingsPolicy.allows(candidate) &&
                    codec.appSettingKey(candidate) == ref.key
            }
            if (key == null ||
                Preference.isAppState(key) ||
                !isPortableBackupPreference(key) ||
                !SharedSettingsPolicy.allows(key)
            ) {
                null
            } else {
                val value = toPreferenceValue(all[key]) ?: return null
                val mangaCategories = if (key in LocalCategoryReferences.keys(Stack.MANGA)) {
                    snapshot?.mangaCategories()
                        ?: getMangaCategories.await().filterNot(Category::isSystemCategory).map(backupCategoryMapper)
                } else {
                    emptyList()
                }
                val animeCategories = if (key in LocalCategoryReferences.keys(Stack.ANIME)) {
                    snapshot?.animeCategories()
                        ?: getAnimeCategories.await().filterNot(Category::isSystemCategory).map(backupCategoryMapper)
                } else {
                    emptyList()
                }
                val single = Backup(
                    backupCategories = mangaCategories,
                    backupAnimeCategories = animeCategories,
                    backupPreferences = listOf(BackupPreference(key, value)),
                )
                codec.encodeSharedSettings(single).singleOrNull { it.ref == ref }
            }
        }
        CloudBackupKind.EXTENSION_STORE -> {
            val target = expectedStore ?: run {
                val mangaStores = snapshot?.mangaStores() ?: getMangaExtensionStore.getAll()
                val mangaMatch = mangaStores
                    .firstOrNull { codec.extensionStoreKey(Stack.MANGA, it.indexUrl) == ref.key }
                if (mangaMatch != null) {
                    Stack.MANGA to mangaMatch.indexUrl
                } else {
                    val animeStores = snapshot?.animeStores() ?: getAnimeExtensionStore.getAll()
                    val animeMatch = animeStores
                        .firstOrNull { codec.extensionStoreKey(Stack.ANIME, it.indexUrl) == ref.key }
                    animeMatch?.let { Stack.ANIME to it.indexUrl }
                }
            }
            when (target?.first) {
                Stack.MANGA -> {
                    val store = (snapshot?.mangaStores() ?: getMangaExtensionStore.getAll())
                        .singleOrNull { it.indexUrl == target.second }
                        ?.let(backupExtensionStoreMapper)
                    store?.let {
                        codec.encodeSharedSettings(Backup(backupMangaExtensionRepo = listOf(it)))
                            .singleOrNull { encoded -> encoded.ref == ref }
                    }
                }
                Stack.ANIME -> {
                    val store = (snapshot?.animeStores() ?: getAnimeExtensionStore.getAll())
                        .singleOrNull { it.indexUrl == target.second }
                        ?.let(backupExtensionStoreMapper)
                    store?.let {
                        codec.encodeSharedSettings(Backup(backupAnimeExtensionRepo = listOf(it)))
                            .singleOrNull { encoded -> encoded.ref == ref }
                    }
                }
                null -> null
            }
        }
        else -> null
    }

    fun describe(value: Backup): Pair<String, String> {
        value.backupPreferences.singleOrNull()?.let { setting ->
            val displayed = when (val stored = setting.value) {
                is IntPreferenceValue -> stored.value.toString()
                is LongPreferenceValue -> stored.value.toString()
                is FloatPreferenceValue -> stored.value.toString()
                is BooleanPreferenceValue -> stored.value.toString()
                is StringPreferenceValue -> stored.value
                is StringSetPreferenceValue -> stored.value.sorted().joinToString(", ")
            }
            val keepFullValue = setting.key == SourcePreferences.INCOGNITO_ANIME_EXTENSIONS ||
                setting.key == SourcePreferences.INCOGNITO_MANGA_EXTENSIONS
            return setting.key to if (keepFullValue) displayed else displayed.take(200)
        }
        val mangaStore = value.backupMangaExtensionRepo.singleOrNull()?.normalized()
        val animeStore = value.backupAnimeExtensionRepo.singleOrNull()?.normalized()
        val (stackLabel, store) = when {
            mangaStore != null -> "Manga" to mangaStore
            animeStore != null -> "Anime" to animeStore
            else -> error("Unsupported settings component")
        }
        val title = "${store.name.ifBlank { store.indexUrl }} ($stackLabel)"
        val details = buildList {
            add(store.indexUrl)
            store.badgeLabel?.takeIf { it.isNotBlank() }?.let { add("Badge: $it") }
            add("Format: ${if (store.isLegacy != false) "legacy" else "v2"}")
            add("Signing key: ${store.signingKey}")
            store.contactWebsite.takeIf { it.isNotBlank() }?.let { add("Website: $it") }
            store.contactDiscord?.takeIf { it.isNotBlank() }?.let { add("Discord: $it") }
            store.extensionListUrl?.takeIf { it.isNotBlank() }?.let { add("Extension list: $it") }
            store.iconUrl?.takeIf { it.isNotBlank() }?.let { add("Icon: $it") }
        }.joinToString("\n")
        return title to details
    }

    suspend fun apply(
        snapshot: Backup,
        previous: Backup?,
        incoming: Backup?,
        isCurrent: () -> Boolean,
        scheduleTasks: Boolean = true,
    ): Boolean {
        val item = incoming ?: checkNotNull(previous)
        val setting = item.backupPreferences.singleOrNull()
        if (setting != null) {
            if (!SharedSettingsPolicy.allows(setting.key)) return false
            val stack = Stack.entries.firstOrNull { setting.key in LocalCategoryReferences.keys(it) }
            val mapped = if (stack != null) {
                LocalCategoryReferences.refresh(stack)
                val latestCategories = when (stack) {
                    Stack.MANGA -> Backup(
                        backupCategories = getMangaCategories.await()
                            .filterNot(Category::isSystemCategory)
                            .map(backupCategoryMapper),
                    )
                    Stack.ANIME -> Backup(
                        backupAnimeCategories = getAnimeCategories.await()
                            .filterNot(Category::isSystemCategory)
                            .map(backupCategoryMapper),
                    )
                }
                val localized = latestCategories.localizeCloudSetting(setting) ?: return false
                if (snapshot.localizeCloudSetting(setting) != localized) return false
                localized
            } else {
                setting
            }
            if (stack != null && incoming != null) {
                val ids = when (val value = mapped.value) {
                    is IntPreferenceValue -> setOf(value.value.toLong())
                    is StringSetPreferenceValue -> value.value.map(String::toLong).toSet()
                    else -> return false
                }
                val identities = CategoryPreferenceWitness.capture(setting.key).orEmpty()
                if (ids.any { it > 0 && it !in identities }) return false
            }
            val expected = snapshot.backupPreferences.singleOrNull { it.key == setting.key }
            val saved = preferences.syncPublicSetting(
                setting.key,
                expected,
                mapped.takeIf {
                    incoming != null
                },
                isCurrent,
            )
            if (saved) {
                if (stack != null) LocalCategoryReferences.refresh(stack)
                if (scheduleTasks) preferences.scheduleTasks()
            }
            return saved
        }
        val mangaStore = item.backupMangaExtensionRepo.singleOrNull()?.normalized()
        if (mangaStore != null) {
            val expected = snapshot.backupMangaExtensionRepo
                .map { it.normalized() }
                .singleOrNull { it.indexUrl == mangaStore.indexUrl }
            return manga.await(inTransaction = true) {
                val current = extension_storeQueries.getOne(mangaStore.indexUrl, ::mapExtensionStore)
                    .executeAsOneOrNull()
                if (!isCurrent() || !expected.matches(current)) {
                    return@await false
                }
                if (incoming == null) {
                    extension_storeQueries.delete(mangaStore.indexUrl)
                } else {
                    if (!mangaStore.validForSync(expected)) {
                        return@await false
                    }
                    extension_storeQueries.upsert(
                        indexUrl = mangaStore.indexUrl,
                        name = mangaStore.name,
                        badgeLabel = mangaStore.badgeLabel ?: mangaStore.name,
                        signingKey = mangaStore.signingKey,
                        contactWebsite = mangaStore.contactWebsite,
                        contactDiscord = mangaStore.contactDiscord,
                        isLegacy = mangaStore.isLegacy ?: true,
                        extensionListUrl = mangaStore.extensionListUrl,
                        iconUrl = mangaStore.iconUrl,
                    )
                }
                check(isCurrent())
                true
            }
        }
        val animeStore = item.backupAnimeExtensionRepo.single().normalized()
        val expected = snapshot.backupAnimeExtensionRepo
            .map { it.normalized() }
            .singleOrNull { it.indexUrl == animeStore.indexUrl }
        return anime.await(inTransaction = true) {
            val current = extension_storeQueries.getOne(animeStore.indexUrl, ::mapExtensionStore)
                .executeAsOneOrNull()
            if (!isCurrent() || !expected.matches(current)) {
                return@await false
            }
            if (incoming == null) {
                extension_storeQueries.delete(animeStore.indexUrl)
            } else {
                if (!animeStore.validForSync(expected)) {
                    return@await false
                }
                extension_storeQueries.upsert(
                    indexUrl = animeStore.indexUrl,
                    name = animeStore.name,
                    badgeLabel = animeStore.badgeLabel ?: animeStore.name,
                    signingKey = animeStore.signingKey,
                    contactWebsite = animeStore.contactWebsite,
                    contactDiscord = animeStore.contactDiscord,
                    isLegacy = animeStore.isLegacy ?: true,
                    extensionListUrl = animeStore.extensionListUrl,
                    iconUrl = animeStore.iconUrl,
                )
            }
            check(isCurrent())
            true
        }
    }

    fun scheduleTasks() {
        preferences.scheduleTasks()
    }

    private fun BackupExtensionStore?.matches(current: ExtensionStore?): Boolean {
        if (this == null || current == null) {
            return this == null && current == null
        }
        val normalized = normalized()
        return normalized.indexUrl == current.indexUrl &&
            normalized.name == current.name &&
            (normalized.badgeLabel ?: normalized.name) == current.badgeLabel &&
            normalized.signingKey == current.signingKey &&
            normalized.contactWebsite == current.contact.website &&
            normalized.contactDiscord == current.contact.discord?.ifBlank { null } &&
            (normalized.isLegacy ?: true) == current.isLegacy &&
            normalized.extensionListUrl == current.extensionListUrl?.ifBlank { null } &&
            normalized.iconUrl == current.iconUrl?.ifBlank { null }
    }

    private fun mapExtensionStore(
        indexUrl: String,
        name: String,
        badgeLabel: String,
        signingKey: String,
        contactWebsite: String,
        contactDiscord: String?,
        isLegacy: Boolean,
        extensionListUrl: String?,
        iconUrl: String?,
    ): ExtensionStore = ExtensionStore(
        indexUrl = indexUrl,
        name = name,
        badgeLabel = badgeLabel,
        signingKey = signingKey,
        contact = ExtensionStore.Contact(
            website = contactWebsite,
            discord = contactDiscord,
        ),
        isLegacy = isLegacy,
        extensionListUrl = extensionListUrl,
        iconUrl = iconUrl,
    )

    @Suppress("UNCHECKED_CAST")
    private fun toPreferenceValue(value: Any?): PreferenceValue? = when (value) {
        is Int -> IntPreferenceValue(value)
        is Long -> LongPreferenceValue(value)
        is Float -> FloatPreferenceValue(value)
        is String -> StringPreferenceValue(value)
        is Boolean -> BooleanPreferenceValue(value)
        is Set<*> -> (value as? Set<String>)?.let { StringSetPreferenceValue(it.toSortedSet()) }
        else -> null
    }

    companion object {
        private val OPTIONS = BackupOptions(
            libraryEntries = false,
            sourceSettings = false,
            privateSettings = false,
            extensions = false,
            customButton = false,
        )
    }
}

internal fun BackupExtensionStore.validForSync(previous: BackupExtensionStore?): Boolean {
    val normalized = normalized()
    if (!normalized.indexUrl.isHttpsUrlWithoutCredentials()) return false
    if (normalized.extensionListUrl != null && !normalized.extensionListUrl.isHttpsUrlWithoutCredentials()) return false
    if (normalized.iconUrl != null && !normalized.iconUrl.isHttpsUrlWithoutCredentials()) return false
    if (normalized.signingKey.isBlank()) return false
    if (previous != null &&
        !ExtensionStore.signingKeysMatch(previous.signingKey, normalized.signingKey) &&
        !ExtensionStore.isPlaceholderSigningKey(previous.signingKey)
    ) {
        return false
    }
    return true
}

private fun String.isHttpsUrlWithoutCredentials(): Boolean {
    val url = toHttpUrlOrNull() ?: return false
    return url.isHttps && url.username.isEmpty() && url.password.isEmpty()
}
