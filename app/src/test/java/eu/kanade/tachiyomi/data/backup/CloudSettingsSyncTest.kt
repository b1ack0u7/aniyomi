package eu.kanade.tachiyomi.data.backup

import aniyomi.domain.sync.causal.Stack
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupCodec
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupComponentRef
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupKind
import eu.kanade.tachiyomi.data.backup.cloud.DevicePlaybackSettings
import eu.kanade.tachiyomi.data.backup.cloud.SettingsTransfer
import eu.kanade.tachiyomi.data.backup.cloud.SharedSettingsPolicy
import eu.kanade.tachiyomi.data.backup.cloud.forAutomaticSharedSettings
import eu.kanade.tachiyomi.data.backup.cloud.hasDevicePlaybackSettings
import eu.kanade.tachiyomi.data.backup.cloud.localizeCloudSetting
import eu.kanade.tachiyomi.data.backup.cloud.settingsTransfer
import eu.kanade.tachiyomi.data.backup.cloud.stableCategoryId
import eu.kanade.tachiyomi.data.backup.cloud.withCloudCategorySettings
import eu.kanade.tachiyomi.data.backup.create.BackupOptions
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupAnime
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupExtension
import eu.kanade.tachiyomi.data.backup.models.BackupExtensionStore
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.BackupSourcePreferences
import eu.kanade.tachiyomi.data.backup.models.BooleanPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.IntPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.LongPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.StringPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.StringSetPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.isPortableBackupPreference
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tachiyomi.core.common.preference.Preference

class CloudSettingsSyncTest {
    @Test
    fun `device security stays in explicit backups but never publishes as automatic shared settings`() {
        val codec = CloudBackupCodec(ProtoBuf)
        val security = listOf(
            BackupPreference("use_biometric_lock", BooleanPreferenceValue(true)),
            BackupPreference("lock_app_after", IntPreferenceValue(0)),
            BackupPreference("secure_screen_v2", StringPreferenceValue("ALWAYS")),
            BackupPreference("hide_notification_content", BooleanPreferenceValue(true)),
        )
        val theme = BackupPreference("pref_theme_mode_key", StringPreferenceValue("DARK"))
        val backup = Backup(backupPreferences = security + theme)
        assertEquals(listOf(theme), backup.forAutomaticSharedSettings().backupPreferences)
        assertEquals(security + theme, backup.backupPreferences)
        val explicit = codec.decode(
            codec.encode(backup, eu.kanade.tachiyomi.data.backup.create.BackupOptions()).asSequence(),
        )
        assertEquals((security + theme).toSet(), explicit.backupPreferences.toSet())
    }

    @Test
    fun `backup scheduling remains local for automatic settings while explicit backups retain its existing key`() {
        val codec = CloudBackupCodec(ProtoBuf)
        val interval = BackupPreference("backup_interval", IntPreferenceValue(0))
        val theme = BackupPreference("pref_theme_mode_key", StringPreferenceValue("DARK"))
        val backup = Backup(backupPreferences = listOf(interval, theme))
        assertEquals(listOf(theme), backup.forAutomaticSharedSettings().backupPreferences)
        assertEquals(listOf(interval, theme), backup.backupPreferences)
        assertFalse(SharedSettingsPolicy.allows(interval.key))
        val scheduleRef = CloudBackupComponentRef(CloudBackupKind.APP_SETTING, codec.appSettingKey(interval.key))
        assertTrue(scheduleRef in SharedSettingsPolicy.excludedReferences(codec))
        val explicit = codec.decode(codec.encode(backup, BackupOptions()).asSequence())
        assertEquals(backup.backupPreferences.toSet(), explicit.backupPreferences.toSet())
        listOf("local_backup_frequency", "cloud_backup_interval", "cloud_backup_scheduled").forEach { key ->
            assertFalse(SharedSettingsPolicy.allows(Preference.appStateKey(key)))
        }
    }

    @Test
    fun `remote security values tombstones and old baselines are excluded even without a local copy`() {
        val codec = CloudBackupCodec(ProtoBuf)
        val theme = CloudBackupComponentRef(CloudBackupKind.APP_SETTING, codec.appSettingKey("pref_theme_mode_key"))
        val excluded = SharedSettingsPolicy.excludedReferences(codec)
        val security = listOf("use_biometric_lock", "lock_app_after", "secure_screen_v2", "hide_notification_content")
        security.forEach { key ->
            assertFalse(SharedSettingsPolicy.allows(key))
            val ref = CloudBackupComponentRef(CloudBackupKind.APP_SETTING, codec.appSettingKey(key))
            assertTrue(ref in excluded)
            assertEquals(setOf(theme), (setOf(ref, theme) + setOf(ref)) - excluded)
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    @Test
    fun `pending backups are reusable only when their metadata excludes playback settings`() {
        val theme = BackupPreference("pref_theme_mode_key", StringPreferenceValue("DARK"))
        val player = BackupPreference("pref_audio_lang", StringPreferenceValue("ja"))
        assertFalse(Backup(backupPreferences = listOf(theme)).hasDevicePlaybackSettings())
        assertTrue(Backup(backupPreferences = listOf(theme, player)).hasDevicePlaybackSettings())
    }

    @Test
    fun `reader and player settings remain in manual backups but never transfer through cloud`() {
        val codec = CloudBackupCodec(ProtoBuf)
        DevicePlaybackSettings.keys.forEach { key ->
            val value = BackupPreference(key, StringPreferenceValue("device value"))
            val manual = Backup(backupPreferences = listOf(value))
            assertEquals(listOf(value), manual.backupPreferences)
            assertTrue(manual.forAutomaticSharedSettings().backupPreferences.isEmpty())
            assertTrue(codec.encode(manual, eu.kanade.tachiyomi.data.backup.create.BackupOptions()).isEmpty())
            val ref = CloudBackupComponentRef(CloudBackupKind.APP_SETTING, codec.appSettingKey(key))
            assertTrue(ref in SharedSettingsPolicy.excludedReferences(codec))
            val legacy = eu.kanade.tachiyomi.data.backup.cloud.CloudBackupComponent(
                ref.kind,
                ref.key,
                ProtoBuf.encodeToByteArray(Backup.serializer(), manual.copy(isLegacy = false)),
            )
            assertTrue(codec.decode(sequenceOf(legacy)).backupPreferences.isEmpty())
        }
    }

    @Test
    fun `automatic settings exclude device check timestamps without altering backup contents`() {
        val timestamp = BackupPreference("last_ext_check", LongPreferenceValue(1_795_734_613_906))
        val theme = BackupPreference("pref_theme_mode_key", StringPreferenceValue("DARK"))
        val backup = Backup(backupPreferences = listOf(timestamp, theme))
        assertEquals(listOf(theme), backup.forAutomaticSharedSettings().backupPreferences)
        assertEquals(listOf(timestamp, theme), backup.backupPreferences)
    }

    @Test
    fun `legacy and namespaced app state are local while user preferences remain shareable`() {
        SharedSettingsPolicy.legacyDeviceStateKeys.forEach { key ->
            assertFalse(SharedSettingsPolicy.allows(key))
            assertFalse(SharedSettingsPolicy.allows(tachiyomi.core.common.preference.Preference.appStateKey(key)))
        }
        SharedSettingsPolicy.deviceHardwareKeys.forEach { key ->
            assertFalse(SharedSettingsPolicy.allows(key))
        }
        assertFalse(SharedSettingsPolicy.allows(tachiyomi.core.common.preference.Preference.privateKey("token")))
        assertTrue(SharedSettingsPolicy.allows("library_sorting_mode"))
        assertTrue(SharedSettingsPolicy.allows("animelib_sorting_mode"))
        assertTrue(SharedSettingsPolicy.allows("pref_theme_mode_key"))
    }

    @Test
    fun `ephemeral counters sort seeds display profile installer and anime parity keys stay device-local`() {
        val codec = CloudBackupCodec(ProtoBuf)
        val excludedKeys = listOf(
            "library_unread_updates_count",
            "library_unseen_updates_count",
            "library_random_anime_sort_seed",
            "library_random_manga_sort_seed",
            "last_catalogue_source",
            "last_anime_catalogue_source",
            "last_used_category",
            "last_used_anime_category",
            "pref_display_profile_key",
            "extension_installer",
        )
        val theme = BackupPreference("pref_theme_mode_key", StringPreferenceValue("DARK"))
        val excludedPrefs = excludedKeys.map { key ->
            BackupPreference(key, StringPreferenceValue("device-local"))
        }
        val excludedRefs = SharedSettingsPolicy.excludedReferences(codec)
        excludedKeys.forEach { key ->
            assertFalse(SharedSettingsPolicy.allows(key))
            assertFalse(SharedSettingsPolicy.allows(Preference.appStateKey(key)))
            assertFalse(isPortableBackupPreference(key))
            assertTrue(CloudBackupComponentRef(CloudBackupKind.APP_SETTING, codec.appSettingKey(key)) in excludedRefs)
        }
        val backup = Backup(backupPreferences = excludedPrefs + theme)
        assertEquals(listOf(theme), backup.forAutomaticSharedSettings().backupPreferences)
    }

    @OptIn(ExperimentalSerializationApi::class)
    @Test
    fun `remote legacy state is ignored even when a device has no local copy of its key`() {
        val codec = CloudBackupCodec(ProtoBuf)
        val legacy = CloudBackupComponentRef(CloudBackupKind.APP_SETTING, codec.appSettingKey("last_ext_check"))
        val theme = CloudBackupComponentRef(CloudBackupKind.APP_SETTING, codec.appSettingKey("pref_theme_mode_key"))
        assertEquals(setOf(theme), setOf(legacy, theme) - SharedSettingsPolicy.excludedReferences(codec))
        assertFalse(
            SharedSettingsPolicy.excludedReferences(codec).contains(
                CloudBackupComponentRef(CloudBackupKind.EXTENSION_REPOSITORY, legacy.key),
            ),
        )
        assertFalse(
            SharedSettingsPolicy.excludedReferences(codec).contains(
                CloudBackupComponentRef(CloudBackupKind.EXTENSION_STORE, legacy.key),
            ),
        )
    }

    @Test
    fun `independent updates pull or publish while a same key collision requires review`() {
        val original = listOf("agreed")
        val phone = listOf("phone")
        val tablet = listOf("tablet")
        assertEquals(SettingsTransfer.PUBLISH, settingsTransfer(phone, original, original, false))
        assertEquals(SettingsTransfer.APPLY, settingsTransfer(original, tablet, original, false))
        assertEquals(SettingsTransfer.REVIEW, settingsTransfer(phone, tablet, original, false))
        assertEquals(SettingsTransfer.AGREE, settingsTransfer(tablet, tablet, original, false))
    }

    @Test
    fun `new keys transfer and deletions require an agreed value or explicit review`() {
        val known = listOf("revision")
        assertEquals(SettingsTransfer.APPLY, settingsTransfer(emptyList(), known, null, false))
        assertEquals(SettingsTransfer.PUBLISH, settingsTransfer(known, emptyList(), null, false))
        assertEquals(SettingsTransfer.APPLY, settingsTransfer(known, emptyList(), known, true))
        assertEquals(SettingsTransfer.PUBLISH, settingsTransfer(emptyList(), known, known, false))
        assertEquals(SettingsTransfer.REVIEW, settingsTransfer(known, emptyList(), null, true))
    }

    @Test
    fun `category filters remap device IDs and wait for missing category references`() {
        val key = "animelib_update_categories_exclude"
        val preference = BackupPreference(key, StringSetPreferenceValue(setOf("19")))
        val phone = Backup(
            backupAnimeCategories = listOf(BackupCategory("Watching", id = 19)),
            backupPreferences = listOf(preference),
        )
        val tablet = Backup(backupAnimeCategories = listOf(BackupCategory("Watching", id = 84)))
        val portable = phone.withCloudCategorySettings().backupPreferences.single()
        assertEquals(
            BackupPreference(key, StringSetPreferenceValue(setOf("84"))),
            tablet.localizeCloudSetting(portable),
        )
        assertNull(Backup().localizeCloudSetting(portable))
    }

    @OptIn(ExperimentalSerializationApi::class)
    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `homonymous categories omit only unresolved shared settings without changing the backup`(stack: Stack) {
        val codec = CloudBackupCodec(ProtoBuf)
        val theme = BackupPreference("pref_theme_mode_key", StringPreferenceValue("DARK"))
        val ambiguous = BackupPreference(defaultCategoryKey(stack), IntPreferenceValue(1))
        val partial = BackupPreference(categorySetKey(stack), StringSetPreferenceValue(setOf("1", "3")))
        val unique = BackupPreference(categorySetKey(stack, excluded = false), StringSetPreferenceValue(setOf("3")))
        val categories = listOf(
            BackupCategory("Watching", id = 1),
            BackupCategory("Watching", id = 2),
            BackupCategory("Unique", id = 3),
        )
        val preferences = listOf(theme, ambiguous, partial, unique)
        val backup = categoryBackup(stack, categories, preferences)
        val original = ProtoBuf.encodeToByteArray(Backup.serializer(), backup)

        val encoded = codec.encodeSharedSettings(backup)
        val restored = codec.decode(encoded.asSequence()).backupPreferences.associateBy { it.key }

        assertEquals(theme, restored[theme.key])
        assertNull(restored[ambiguous.key])
        assertNull(restored[partial.key])
        assertEquals(
            unique.copy(value = StringSetPreferenceValue(setOf(stableCategoryId("Unique").toString()))),
            restored[unique.key],
        )
        assertEquals(preferences, backup.backupPreferences)
        assertEquals(categories, if (stack == Stack.MANGA) backup.backupCategories else backup.backupAnimeCategories)
        assertArrayEquals(original, ProtoBuf.encodeToByteArray(Backup.serializer(), backup))
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `incoming category settings wait for ambiguity without blocking a unique reference`(stack: Stack) {
        val receiver = categoryBackup(
            stack,
            listOf(
                BackupCategory("Watching", id = 84),
                BackupCategory("Watching", id = 85),
                BackupCategory("Unique", id = 86),
            ),
        )
        val ambiguous = BackupPreference(defaultCategoryKey(stack), IntPreferenceValue(stableCategoryId("Watching")))
        val unique = BackupPreference(defaultCategoryKey(stack), IntPreferenceValue(stableCategoryId("Unique")))
        val partial = BackupPreference(
            categorySetKey(stack),
            StringSetPreferenceValue(
                setOf(stableCategoryId("Watching").toString(), stableCategoryId("Unique").toString()),
            ),
        )
        val theme = BackupPreference("pref_theme_mode_key", StringPreferenceValue("DARK"))

        assertNull(receiver.localizeCloudSetting(ambiguous))
        assertNull(receiver.localizeCloudSetting(partial))
        assertEquals(unique.copy(value = IntPreferenceValue(86)), receiver.localizeCloudSetting(unique))
        assertEquals(theme, receiver.localizeCloudSetting(theme))
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `different category names with a portable hash collision remain unresolved`(stack: Stack) {
        val codec = CloudBackupCodec(ProtoBuf)
        val first = "Category 27602"
        val second = "Category 35458"
        assertEquals(stableCategoryId(first), stableCategoryId(second))
        val theme = BackupPreference("pref_theme_mode_key", StringPreferenceValue("DARK"))
        val reference = BackupPreference(defaultCategoryKey(stack), IntPreferenceValue(1))
        val backup = categoryBackup(
            stack,
            listOf(BackupCategory(first, id = 1), BackupCategory(second, id = 2)),
            listOf(theme, reference),
        )

        assertEquals(listOf(theme), codec.decode(codec.encodeSharedSettings(backup).asSequence()).backupPreferences)
        assertNull(backup.localizeCloudSetting(reference.copy(value = IntPreferenceValue(stableCategoryId(first)))))
        assertThrows<IllegalArgumentException> { codec.encode(backup, BackupOptions()) }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `explicit cloud backups still reject homonymous category identities`(stack: Stack) {
        val backup = categoryBackup(
            stack,
            listOf(BackupCategory("Watching", id = 1), BackupCategory("Watching", id = 2)),
        )

        assertThrows<IllegalArgumentException> { CloudBackupCodec(ProtoBuf).encode(backup, BackupOptions()) }
        assertThrows<IllegalArgumentException> {
            CloudBackupCodec(ProtoBuf).encode(backup, BackupOptions(categories = false))
        }
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `shared category sets never publish a partial mapping and retain empty and default choices`(stack: Stack) {
        val codec = CloudBackupCodec(ProtoBuf)
        val key = categorySetKey(stack)
        val categories = listOf(BackupCategory("Unique", id = 3))
        for (value in listOf(setOf("3", "99"), setOf("3", "not-an-id"))) {
            val reference = BackupPreference(key, StringSetPreferenceValue(value))
            val backup = categoryBackup(stack, categories, listOf(reference))
            assertTrue(codec.encodeSharedSettings(backup).isEmpty())
        }
        val empty = BackupPreference(key, StringSetPreferenceValue(emptySet()))
        val default = BackupPreference(defaultCategoryKey(stack), IntPreferenceValue(-1))
        val backup = categoryBackup(stack, categories, listOf(empty, default))
        assertEquals(
            setOf(empty, default),
            codec.decode(codec.encodeSharedSettings(backup).asSequence()).backupPreferences.toSet(),
        )
        assertEquals(default, backup.localizeCloudSetting(default))
        assertEquals(empty, backup.localizeCloudSetting(empty))

        val uncategorized = BackupPreference(defaultCategoryKey(stack), IntPreferenceValue(0))
        assertEquals(uncategorized, backup.localizeCloudSetting(uncategorized))
        val defaultBackup = categoryBackup(stack, categories, listOf(uncategorized))
        assertEquals(
            listOf(uncategorized),
            codec.decode(codec.encodeSharedSettings(defaultBackup).asSequence()).backupPreferences,
        )
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `duplicate local category IDs cannot select an arbitrary portable identity`(stack: Stack) {
        val codec = CloudBackupCodec(ProtoBuf)
        val reference = BackupPreference(defaultCategoryKey(stack), IntPreferenceValue(1))
        val backup = categoryBackup(
            stack,
            listOf(BackupCategory("First", id = 1), BackupCategory("Second", id = 1)),
            listOf(reference),
        )

        assertTrue(codec.encodeSharedSettings(backup).isEmpty())
        assertNull(backup.localizeCloudSetting(reference.copy(value = IntPreferenceValue(stableCategoryId("First")))))
        assertNull(backup.localizeCloudSetting(reference.copy(value = IntPreferenceValue(stableCategoryId("Second")))))
    }

    @Test
    fun `shared encoding limits component kinds and retains policy exclusions and stable set ordering`() {
        val codec = CloudBackupCodec(ProtoBuf)
        val theme = BackupPreference("pref_theme_mode_key", StringPreferenceValue("DARK"))
        val publicSet = BackupPreference("public_set", StringSetPreferenceValue(linkedSetOf("b", "a")))
        val excluded = listOf(
            BackupPreference("secure_screen_v2", StringPreferenceValue("ALWAYS")),
            BackupPreference("pref_audio_lang", StringPreferenceValue("ja")),
            BackupPreference("last_ext_check", LongPreferenceValue(1)),
            BackupPreference(Preference.privateKey("token"), StringPreferenceValue("not-shared")),
        )
        val mangaStore = BackupExtensionStore(
            indexUrl = "https://repo.example/manga/index.pb",
            name = "Manga",
            badgeLabel = "Manga",
            contactWebsite = "",
            signingKey = "fingerprint",
            isLegacy = false,
        )
        val animeStore = BackupExtensionStore(
            indexUrl = "https://repo.example/anime/repo.json",
            name = "Anime",
            badgeLabel = "Anime",
            contactWebsite = "",
            signingKey = "fingerprint",
            isLegacy = true,
        )
        val backup = Backup(
            backupManga = listOf(BackupManga(source = 1, url = "/manga")),
            backupAnime = listOf(BackupAnime(source = 2, url = "/anime")),
            backupPreferences = excluded + theme + publicSet,
            backupSourcePreferences = listOf(BackupSourcePreferences("source_1", listOf(theme))),
            backupExtensions = listOf(BackupExtension("extension.pkg", byteArrayOf(1))),
            backupMangaExtensionRepo = listOf(mangaStore),
            backupAnimeExtensionRepo = listOf(animeStore),
        )
        val encoded = codec.encodeSharedSettings(backup)
        val restored = codec.decode(encoded.asSequence())

        assertEquals(
            setOf(CloudBackupKind.APP_SETTING, CloudBackupKind.EXTENSION_STORE),
            encoded.map { it.kind }.toSet(),
        )
        assertEquals(setOf(theme, publicSet), restored.backupPreferences.toSet())
        assertEquals(1, restored.backupMangaExtensionRepo.size)
        assertEquals(1, restored.backupAnimeExtensionRepo.size)
        assertTrue(restored.backupManga.isEmpty())
        assertTrue(restored.backupAnime.isEmpty())
        assertTrue(restored.backupSourcePreferences.isEmpty())
        assertTrue(restored.backupExtensions.isEmpty())
        val reordered = publicSet.copy(value = StringSetPreferenceValue(linkedSetOf("a", "b")))
        val reversed = backup.copy(backupPreferences = excluded + theme + reordered)
        assertEquals(
            encoded.map { it.payload.toList() },
            codec.encodeSharedSettings(reversed).map { it.payload.toList() },
        )
    }

    @Test
    fun `incognito extension sets are portable and shared with sorted ordering while global incognito stays local`() {
        val codec = CloudBackupCodec(ProtoBuf)
        val mangaIncognito = BackupPreference(
            "incognito_manga_extensions",
            StringSetPreferenceValue(linkedSetOf("pkg.z", "pkg.a")),
        )
        val animeIncognito = BackupPreference(
            "incognito_anime_extensions",
            StringSetPreferenceValue(linkedSetOf("pkg.y", "pkg.b")),
        )
        val globalIncognito = BackupPreference(
            Preference.appStateKey("incognito_mode"),
            BooleanPreferenceValue(true),
        )
        val legacyIncognito = BackupPreference("incognito_mode", BooleanPreferenceValue(true))

        assertTrue(isPortableBackupPreference(mangaIncognito.key))
        assertTrue(isPortableBackupPreference(animeIncognito.key))
        assertTrue(SharedSettingsPolicy.allows(mangaIncognito.key))
        assertTrue(SharedSettingsPolicy.allows(animeIncognito.key))
        assertFalse(isPortableBackupPreference(globalIncognito.key))
        assertFalse(isPortableBackupPreference(legacyIncognito.key))
        assertFalse(SharedSettingsPolicy.allows(globalIncognito.key))
        assertFalse(SharedSettingsPolicy.allows(legacyIncognito.key))

        val backup = Backup(
            backupPreferences = listOf(mangaIncognito, animeIncognito, globalIncognito, legacyIncognito),
        )
        val encoded = codec.encodeSharedSettings(backup)
        val restored = codec.decode(encoded.asSequence())
        assertEquals(
            setOf(CloudBackupKind.APP_SETTING),
            encoded.map { it.kind }.toSet(),
        )
        assertEquals(setOf(mangaIncognito, animeIncognito), restored.backupPreferences.toSet())

        val sortedOrder = Backup(
            backupPreferences = listOf(
                BackupPreference("incognito_manga_extensions", StringSetPreferenceValue(linkedSetOf("pkg.a", "pkg.z"))),
                BackupPreference("incognito_anime_extensions", StringSetPreferenceValue(linkedSetOf("pkg.b", "pkg.y"))),
            ),
        )
        assertEquals(
            encoded.map { it.payload.toList() },
            codec.encodeSharedSettings(sortedOrder).map { it.payload.toList() },
        )
    }

    private fun categoryBackup(
        stack: Stack,
        categories: List<BackupCategory>,
        preferences: List<BackupPreference> = emptyList(),
    ): Backup = if (stack == Stack.MANGA) {
        Backup(backupCategories = categories, backupPreferences = preferences)
    } else {
        Backup(backupAnimeCategories = categories, backupPreferences = preferences)
    }

    private fun defaultCategoryKey(stack: Stack) =
        if (stack == Stack.MANGA) "default_category" else "default_anime_category"

    private fun categorySetKey(stack: Stack, excluded: Boolean = true): String {
        val prefix = if (stack == Stack.MANGA) "library_update_categories" else "animelib_update_categories"
        return if (excluded) "${prefix}_exclude" else prefix
    }
}
