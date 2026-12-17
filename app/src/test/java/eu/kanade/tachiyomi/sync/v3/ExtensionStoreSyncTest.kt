package eu.kanade.tachiyomi.sync.v3

import android.content.Context
import aniyomi.domain.sync.causal.Stack
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import data.History
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupCodec
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupComponent
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupComponentRef
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupKind
import eu.kanade.tachiyomi.data.backup.cloud.ref
import eu.kanade.tachiyomi.data.backup.create.BackupCreator
import eu.kanade.tachiyomi.data.backup.create.BackupOptions
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupExtensionStore
import eu.kanade.tachiyomi.data.backup.models.backupExtensionStoreMapper
import eu.kanade.tachiyomi.data.backup.restore.ReviewedBackupSection
import eu.kanade.tachiyomi.data.backup.restore.id
import eu.kanade.tachiyomi.data.backup.restore.restorers.PreferenceRestorer
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.protobuf.ProtoNumber
import mihon.data.repository.anime.AnimeExtensionStoreRepositoryImpl
import mihon.data.repository.manga.MangaExtensionStoreRepositoryImpl
import mihon.domain.extensionstore.anime.interactor.GetAnimeExtensionStore
import mihon.domain.extensionstore.manga.interactor.GetMangaExtensionStore
import mihon.domain.extensionstore.model.ExtensionStore
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.data.AnimeUpdateStrategyColumnAdapter
import tachiyomi.data.Database
import tachiyomi.data.DateColumnAdapter
import tachiyomi.data.FetchTypeColumnAdapter
import tachiyomi.data.MangaUpdateStrategyColumnAdapter
import tachiyomi.data.MemoColumnAdapter
import tachiyomi.data.StringListColumnAdapter
import tachiyomi.data.handlers.anime.AndroidAnimeDatabaseHandler
import tachiyomi.data.handlers.manga.AndroidMangaDatabaseHandler
import tachiyomi.domain.category.anime.interactor.GetAnimeCategories
import tachiyomi.domain.category.manga.interactor.GetMangaCategories
import tachiyomi.mi.data.AnimeDatabase
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import data.Chapter as SqlChapter
import data.Manga as SqlManga
import dataanime.Anime as SqlAnime
import dataanime.Anime_history as SqlAnimeHistory

@OptIn(ExperimentalSerializationApi::class)
class ExtensionStoreSyncTest {

    @Serializable
    private data class LegacyWireRepo(
        @ProtoNumber(1) val baseUrl: String,
        @ProtoNumber(2) val name: String,
        @ProtoNumber(3) val shortName: String? = null,
        @ProtoNumber(4) val website: String,
        @ProtoNumber(5) val signingKeyFingerprint: String,
    )

    @Serializable
    private data class LegacyWireBackup(
        @ProtoNumber(106) val backupMangaExtensionRepo: List<LegacyWireRepo> = emptyList(),
        @ProtoNumber(500) val isLegacy: Boolean = true,
        @ProtoNumber(505) val backupAnimeExtensionRepo: List<LegacyWireRepo> = emptyList(),
    )

    @Test
    fun `CloudBackupCodec validates legacy EXTENSION_REPOSITORY wire parity and gates EXTENSION_STORE`() {
        val codec = CloudBackupCodec(ProtoBuf, supportsExtensionStore = true)
        val legacyCodec = CloudBackupCodec(ProtoBuf, supportsExtensionStore = false)

        // Legacy EXTENSION_REPOSITORY with empty shortName ("") and null shortName both validate before normalizing!
        val legacyBlankShort = LegacyWireBackup(
            isLegacy = false,
            backupMangaExtensionRepo = listOf(
                LegacyWireRepo(
                    baseUrl = "https://legacy.example/manga",
                    name = "Legacy Manga",
                    shortName = "",
                    website = "https://legacy.example",
                    signingKeyFingerprint = "abc123",
                ),
            ),
        )
        val legacyNullShort = LegacyWireBackup(
            isLegacy = false,
            backupAnimeExtensionRepo = listOf(
                LegacyWireRepo(
                    baseUrl = "https://legacy.example/anime",
                    name = "Legacy Anime",
                    shortName = null,
                    website = "",
                    signingKeyFingerprint = "def456",
                ),
            ),
        )
        val legacyMangaComponent = CloudBackupComponent(
            kind = CloudBackupKind.EXTENSION_REPOSITORY,
            key = codec.extensionStoreKey(Stack.MANGA, "https://legacy.example/manga"),
            payload = ProtoBuf.encodeToByteArray(LegacyWireBackup.serializer(), legacyBlankShort),
        )
        val legacyAnimeComponent = CloudBackupComponent(
            kind = CloudBackupKind.EXTENSION_REPOSITORY,
            key = codec.extensionStoreKey(Stack.ANIME, "https://legacy.example/anime"),
            payload = ProtoBuf.encodeToByteArray(LegacyWireBackup.serializer(), legacyNullShort),
        )

        val decodedLegacy = codec.decode(sequenceOf(legacyMangaComponent, legacyAnimeComponent))
        decodedLegacy.backupMangaExtensionRepo.single() shouldBe BackupExtensionStore(
            indexUrl = "https://legacy.example/manga/repo.json",
            name = "Legacy Manga",
            badgeLabel = "Legacy Manga",
            contactWebsite = "https://legacy.example",
            signingKey = "abc123",
            isLegacy = true,
        )
        decodedLegacy.backupAnimeExtensionRepo.single() shouldBe BackupExtensionStore(
            indexUrl = "https://legacy.example/anime/repo.json",
            name = "Legacy Anime",
            badgeLabel = "Legacy Anime",
            contactWebsite = "",
            signingKey = "def456",
            isLegacy = true,
        )

        // Gating when supportsExtensionStore == false.
        val v2Store = BackupExtensionStore(
            indexUrl = "https://v2.example/index.pb",
            name = "V2 Store",
            badgeLabel = "V2",
            contactWebsite = "https://v2.example",
            signingKey = "998877",
            contactDiscord = "https://discord.gg/v2",
            isLegacy = false,
            extensionListUrl = "https://v2.example/list.pb",
            iconUrl = "https://v2.example/icon.png",
        )
        val backup = Backup(backupMangaExtensionRepo = listOf(v2Store))
        (CloudBackupKind.EXTENSION_STORE in legacyCodec.kinds(BackupOptions())) shouldBe false
        legacyCodec.encode(backup, BackupOptions()).none {
            it.kind == CloudBackupKind.EXTENSION_STORE || it.kind == CloudBackupKind.EXTENSION_REPOSITORY
        } shouldBe true
        legacyCodec.encodeSharedSettings(backup) shouldBe emptyList()
        legacyCodec.encodeRestored(
            backup,
            BackupOptions(libraryEntries = false, categories = false, appSettings = false, sourceSettings = false),
            setOf(ReviewedBackupSection.MANGA_EXTENSION_REPOS.id(v2Store.indexUrl)),
        ) shouldBe emptyList()

        // When supportsExtensionStore == true, round-trip preserves all 9 fields under EXTENSION_STORE.
        val encoded = codec.encodeSharedSettings(backup)
        encoded.single().kind shouldBe CloudBackupKind.EXTENSION_STORE
        codec.decode(encoded.asSequence()).backupMangaExtensionRepo.single() shouldBe v2Store
    }

    @Test
    fun `LatteServerAdmission parses extension-store-v1 capability from session`() = runBlocking<Unit> {
        fun openWithCapabilities(capabilities: List<String>): LatteServerAdmission {
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                val body = buildJsonObject {
                    put("issuer", "https://issuer.invalid")
                    put("subject", "user-1")
                    put("environment", "prod")
                    put("recoveryGeneration", "gen-1")
                    put("capabilities", JsonArray(capabilities.map(::JsonPrimitive)))
                }
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toString().toResponseBody("application/json".toMediaType()))
                    .build()
            }.build()
            val tokens = object : LatteAccessTokens {
                override suspend fun accessToken(refresh: Boolean) = "token"
                override fun invalidate() = Unit
                override fun reportFailure(code: String) = Unit
            }
            val transport = LatteSyncTransport("https://sync.invalid", tokens, { true }, client)
            return runBlocking { LatteServerAdmission.open(transport, "https://issuer.invalid") { true } }
        }

        openWithCapabilities(listOf("extension-store-v1")).supportsExtensionStore shouldBe true
        openWithCapabilities(listOf("delivery-status-v1")).supportsExtensionStore shouldBe false
    }

    @Test
    fun `CloudSettingsLocal validates URLs, allows tombstone delete, checks 9 fields, and describes stores`() =
        runBlocking<Unit> {
            SyncDbFixture().use { fixture ->
                val codec = CloudBackupCodec(ProtoBuf, supportsExtensionStore = true)
                val settingsLocal = fixture.settingsLocal(codec)

                val validStore = BackupExtensionStore(
                    indexUrl = "https://store.example/index.pb",
                    name = "Keiyoushi",
                    badgeLabel = "KS",
                    contactWebsite = "https://keiyoushi.example",
                    signingKey = "aabbcc",
                    contactDiscord = "https://discord.gg/ks",
                    isLegacy = false,
                    extensionListUrl = "https://store.example/extensions.pb",
                    iconUrl = "https://store.example/icon.png",
                )

                // validForSync checks HTTPS + no credentials on URLs, non-blank key, and pinning.
                validStore.validForSync(null) shouldBe true
                validStore.copy(indexUrl = "http://store.example/index.pb").validForSync(null) shouldBe false
                validStore.copy(indexUrl = "https://user:pass@store.example/index.pb").validForSync(null) shouldBe false
                validStore.copy(extensionListUrl = "http://store.example/list.pb").validForSync(null) shouldBe false
                validStore.copy(iconUrl = "https://user:pass@store.example/icon.png").validForSync(null) shouldBe false
                validStore.copy(signingKey = "   ").validForSync(null) shouldBe false
                validStore.copy(signingKey = "different").validForSync(validStore) shouldBe false
                validStore.copy(signingKey = "AABBCC").validForSync(validStore) shouldBe true
                validStore.validForSync(validStore.copy(signingKey = ExtensionStore.NO_SIGNING_KEY)) shouldBe true

                // describe() includes stack + all non-empty differentiating fields.
                val (mangaLabel, mangaDetails) = settingsLocal.describe(
                    Backup(backupMangaExtensionRepo = listOf(validStore)),
                )
                mangaLabel shouldBe "Keiyoushi (Manga)"
                mangaDetails shouldContain "https://store.example/index.pb"
                mangaDetails shouldContain "Badge: KS"
                mangaDetails shouldContain "Format: v2"
                mangaDetails shouldContain "Signing key: aabbcc"
                mangaDetails shouldContain "Website: https://keiyoushi.example"
                mangaDetails shouldContain "Discord: https://discord.gg/ks"
                mangaDetails shouldContain "Extension list: https://store.example/extensions.pb"
                mangaDetails shouldContain "Icon: https://store.example/icon.png"

                val (animeLabel, animeDetails) = settingsLocal.describe(
                    Backup(backupAnimeExtensionRepo = listOf(validStore.copy(isLegacy = true, contactDiscord = null))),
                )
                animeLabel shouldBe "Keiyoushi (Anime)"
                animeDetails shouldContain "Format: legacy"

                // Apply insert into SQLite.
                settingsLocal.apply(
                    snapshot = Backup(),
                    previous = null,
                    incoming = Backup(backupMangaExtensionRepo = listOf(validStore)),
                    isCurrent = { true },
                ) shouldBe true
                fixture.getMangaStores().single().iconUrl shouldBe "https://store.example/icon.png"

                // Stale snapshot (e.g. iconUrl changed locally) fails matches() across all 9 fields.
                val staleBackup = Backup(
                    backupMangaExtensionRepo = listOf(validStore.copy(iconUrl = "https://other/i.png")),
                )
                settingsLocal.apply(
                    snapshot = staleBackup,
                    previous = staleBackup,
                    incoming = Backup(backupMangaExtensionRepo = listOf(validStore.copy(name = "Updated"))),
                    isCurrent = { true },
                ) shouldBe false

                // Deleting an invalid (http://) local store via tombstone (incoming == null) MUST succeed!
                val httpStore = BackupExtensionStore(
                    indexUrl = "http://insecure.example/repo.json",
                    name = "Insecure",
                    badgeLabel = "Insecure",
                    contactWebsite = "",
                    signingKey = "",
                    isLegacy = true,
                )
                fixture.mangaDb.extension_storeQueries.upsert(
                    indexUrl = httpStore.indexUrl,
                    name = httpStore.name,
                    badgeLabel = httpStore.badgeLabel!!,
                    signingKey = httpStore.signingKey,
                    contactWebsite = httpStore.contactWebsite,
                    contactDiscord = null,
                    isLegacy = true,
                    extensionListUrl = null,
                    iconUrl = null,
                )
                settingsLocal.apply(
                    snapshot = Backup(backupMangaExtensionRepo = listOf(httpStore)),
                    previous = Backup(backupMangaExtensionRepo = listOf(httpStore)),
                    incoming = null,
                    isCurrent = { true },
                ) shouldBe true
                fixture.getMangaStores().none { it.indexUrl == httpStore.indexUrl } shouldBe true
            }
        }

    @Test
    fun `legacy bootstrap migrates read-only, never resurrects after tombstone, and prunes stale baseline`(
        @TempDir tempDir: File,
    ) = runBlocking<Unit> {
        SyncDbFixture().use { fixture ->
            val codec = CloudBackupCodec(ProtoBuf, supportsExtensionStore = true)
            val server = StoreSyncTestServer()

            // Seed legacy EXTENSION_REPOSITORY docs (one valid manga, one valid anime, one invalid http://).
            val legacyManga = LegacyWireBackup(
                isLegacy = false,
                backupMangaExtensionRepo = listOf(
                    LegacyWireRepo(
                        baseUrl = "https://manga.example/repo",
                        name = "Legacy Manga",
                        shortName = null,
                        website = "https://manga.example",
                        signingKeyFingerprint = "manga-key",
                    ),
                ),
            )
            val legacyAnime = LegacyWireBackup(
                isLegacy = false,
                backupAnimeExtensionRepo = listOf(
                    LegacyWireRepo(
                        baseUrl = "https://anime.example/repo",
                        name = "Legacy Anime",
                        shortName = "LA",
                        website = "https://anime.example",
                        signingKeyFingerprint = "anime-key",
                    ),
                ),
            )
            val legacyHttp = LegacyWireBackup(
                isLegacy = false,
                backupMangaExtensionRepo = listOf(
                    LegacyWireRepo(
                        baseUrl = "http://bad.example/repo",
                        name = "Bad Http",
                        shortName = null,
                        website = "",
                        signingKeyFingerprint = "bad-key",
                    ),
                ),
            )
            val legacyMangaRef = CloudBackupComponentRef(
                CloudBackupKind.EXTENSION_REPOSITORY,
                codec.extensionStoreKey(Stack.MANGA, "https://manga.example/repo"),
            )
            val legacyAnimeRef = CloudBackupComponentRef(
                CloudBackupKind.EXTENSION_REPOSITORY,
                codec.extensionStoreKey(Stack.ANIME, "https://anime.example/repo"),
            )
            val legacyHttpRef = CloudBackupComponentRef(
                CloudBackupKind.EXTENSION_REPOSITORY,
                codec.extensionStoreKey(Stack.MANGA, "http://bad.example/repo"),
            )
            server.putComponent(
                CloudBackupComponent(
                    legacyMangaRef.kind,
                    legacyMangaRef.key,
                    ProtoBuf.encodeToByteArray(LegacyWireBackup.serializer(), legacyManga),
                ),
            )
            server.putComponent(
                CloudBackupComponent(
                    legacyAnimeRef.kind,
                    legacyAnimeRef.key,
                    ProtoBuf.encodeToByteArray(LegacyWireBackup.serializer(), legacyAnime),
                ),
            )
            server.putComponent(
                CloudBackupComponent(
                    legacyHttpRef.kind,
                    legacyHttpRef.key,
                    ProtoBuf.encodeToByteArray(LegacyWireBackup.serializer(), legacyHttp),
                ),
            )

            // Seed a stale EXTENSION_REPOSITORY entry in settingsBaseline to verify pruning.
            val baseline = LatteComponentBaseline(tempDir, "ns", "settings", fileSnapshotIO)
            baseline.write(mapOf(legacyMangaRef to listOf("stale-hash")))

            val settingsLocal = fixture.settingsLocal(codec)
            val status = syncCloudSettingsOnce(
                codec = codec,
                settings = settingsLocal,
                components = server.client(),
                settingsBaseline = baseline,
                namespace = "ns",
                settingsKinds = setOf(CloudBackupKind.APP_SETTING, CloudBackupKind.EXTENSION_STORE),
                discardStalePending = {},
                eligible = { true },
                resolution = null,
            )

            status.conflicts shouldBe emptyList()
            // Valid manga + anime bootstrapped locally with normalized /repo.json and isLegacy = true; http:// skipped.
            fixture.getMangaStores().map { it.indexUrl } shouldBe listOf("https://manga.example/repo/repo.json")
            fixture.getMangaStores().single().isLegacy shouldBe true
            fixture.getMangaStores().single().badgeLabel shouldBe "Legacy Manga"
            fixture.getAnimeStores().map { it.indexUrl } shouldBe listOf("https://anime.example/repo/repo.json")
            fixture.getAnimeStores().single().badgeLabel shouldBe "LA"

            // Published to EXTENSION_STORE and NEVER tombstoned/modified EXTENSION_REPOSITORY!
            val publishedStores = server.remote.filterKeys { it.kind == CloudBackupKind.EXTENSION_STORE }
            publishedStores.keys shouldContainExactlyInAnyOrder listOf(
                CloudBackupComponentRef(
                    CloudBackupKind.EXTENSION_STORE,
                    codec.extensionStoreKey(Stack.MANGA, "https://manga.example/repo/repo.json"),
                ),
                CloudBackupComponentRef(
                    CloudBackupKind.EXTENSION_STORE,
                    codec.extensionStoreKey(Stack.ANIME, "https://anime.example/repo/repo.json"),
                ),
            )
            server.remote[legacyMangaRef]?.hashes?.isNotEmpty() shouldBe true
            server.remote[legacyAnimeRef]?.hashes?.isNotEmpty() shouldBe true
            // Stale EXTENSION_REPOSITORY baseline key pruned!
            baseline.read().keys.none { it.kind == CloudBackupKind.EXTENSION_REPOSITORY } shouldBe true

            // Now delete all local stores and sync -> tombstones published on EXTENSION_STORE.
            fixture.mangaDb.extension_storeQueries.delete("https://manga.example/repo/repo.json")
            fixture.animeDb.extension_storeQueries.delete("https://anime.example/repo/repo.json")
            syncCloudSettingsOnce(
                codec = codec,
                settings = settingsLocal,
                components = server.client(),
                settingsBaseline = baseline,
                namespace = "ns",
                settingsKinds = setOf(CloudBackupKind.APP_SETTING, CloudBackupKind.EXTENSION_STORE),
                discardStalePending = {},
                eligible = { true },
                resolution = null,
            ).conflicts shouldBe emptyList()

            // Verify tombstones exist on server.
            publishedStores.keys.forEach { ref ->
                server.remote[ref]?.hashes shouldBe emptyList()
            }

            // Subsequent sync with 0 local stores and tombstones on EXTENSION_STORE MUST NOT resurrect legacy repos!
            val legacyReadsBefore = server.legacyReadCalls.get()
            syncCloudSettingsOnce(
                codec = codec,
                settings = settingsLocal,
                components = server.client(),
                settingsBaseline = baseline,
                namespace = "ns",
                settingsKinds = setOf(CloudBackupKind.APP_SETTING, CloudBackupKind.EXTENSION_STORE),
                discardStalePending = {},
                eligible = { true },
                resolution = null,
            ).conflicts shouldBe emptyList()

            server.legacyReadCalls.get() shouldBe legacyReadsBefore
            fixture.getMangaStores() shouldBe emptyList()
            fixture.getAnimeStores() shouldBe emptyList()
        }
    }

    @Test
    fun `store review conflicts and failed apply pinning conflicts both set isExtensionStore true`(
        @TempDir tempDir: File,
    ) = runBlocking<Unit> {
        SyncDbFixture().use { fixture ->
            val codec = CloudBackupCodec(ProtoBuf, supportsExtensionStore = true)
            val server = StoreSyncTestServer()

            val localStore = BackupExtensionStore(
                indexUrl = "https://keiyoushi.example/index.pb",
                name = "Keiyoushi",
                badgeLabel = "KS",
                contactWebsite = "https://keiyoushi.example",
                signingKey = "local-key",
                isLegacy = false,
            )
            val cloudDifferentKey = localStore.copy(signingKey = "cloud-evil-key")
            val storeRef = CloudBackupComponentRef(
                CloudBackupKind.EXTENSION_STORE,
                codec.extensionStoreKey(Stack.MANGA, localStore.indexUrl),
            )

            // Seed local store + cloud store with different signing key.
            fixture.mangaDb.extension_storeQueries.upsert(
                indexUrl = localStore.indexUrl,
                name = localStore.name,
                badgeLabel = localStore.badgeLabel!!,
                signingKey = localStore.signingKey,
                contactWebsite = localStore.contactWebsite,
                contactDiscord = null,
                isLegacy = false,
                extensionListUrl = null,
                iconUrl = null,
            )
            val localComponent = codec.encodeSharedSettings(
                Backup(backupMangaExtensionRepo = listOf(localStore)),
            ).single()
            val cloudComponent = codec.encodeSharedSettings(
                Backup(backupMangaExtensionRepo = listOf(cloudDifferentKey)),
            ).single()
            server.putComponent(cloudComponent)

            // Case 1: REVIEW path (no baseline -> both local and remote differ -> REVIEW conflict).
            val baselineReview = LatteComponentBaseline(File(tempDir, "review"), "ns", "settings", fileSnapshotIO)
            val reviewStatus = syncCloudSettingsOnce(
                codec = codec,
                settings = fixture.settingsLocal(codec),
                components = server.client(),
                settingsBaseline = baselineReview,
                namespace = "ns",
                settingsKinds = setOf(CloudBackupKind.APP_SETTING, CloudBackupKind.EXTENSION_STORE),
                discardStalePending = {},
                eligible = { true },
                resolution = null,
            )
            reviewStatus.conflicts.size shouldBe 1
            reviewStatus.conflicts.single().isExtensionStore shouldBe true
            reviewStatus.conflicts.single().label shouldBe "Keiyoushi (Manga)"

            // Case 2: APPLY failure path (baseline == local -> APPLY attempted -> pinning rejects -> conflict!).
            val baselineApply = LatteComponentBaseline(File(tempDir, "apply"), "ns", "settings", fileSnapshotIO)
            baselineApply.write(mapOf(storeRef to listOf(sha256(localComponent.payload))))
            val applyStatus = syncCloudSettingsOnce(
                codec = codec,
                settings = fixture.settingsLocal(codec),
                components = server.client(),
                settingsBaseline = baselineApply,
                namespace = "ns",
                settingsKinds = setOf(CloudBackupKind.APP_SETTING, CloudBackupKind.EXTENSION_STORE),
                discardStalePending = {},
                eligible = { true },
                resolution = null,
            )
            applyStatus.conflicts.size shouldBe 1
            applyStatus.conflicts.single().isExtensionStore shouldBe true
            applyStatus.conflicts.single().label shouldBe "Keiyoushi (Manga)"
            // Local store signing key was NOT overwritten!
            fixture.getMangaStores().single().signingKey shouldBe "local-key"
        }
    }

    @Test
    fun `concurrent two-device legacy bootstrap converges to AGREE with zero conflicts`(
        @TempDir tempDir: File,
    ) = runBlocking<Unit> {
        val codec = CloudBackupCodec(ProtoBuf, supportsExtensionStore = true)
        val server = StoreSyncTestServer()
        val legacyManga = LegacyWireBackup(
            isLegacy = false,
            backupMangaExtensionRepo = listOf(
                LegacyWireRepo(
                    baseUrl = "https://shared.example/repo",
                    name = "Shared Store",
                    shortName = null,
                    website = "https://shared.example",
                    signingKeyFingerprint = "shared-key",
                ),
            ),
        )
        server.putComponent(
            CloudBackupComponent(
                CloudBackupKind.EXTENSION_REPOSITORY,
                codec.extensionStoreKey(Stack.MANGA, "https://shared.example/repo"),
                ProtoBuf.encodeToByteArray(LegacyWireBackup.serializer(), legacyManga),
            ),
        )

        SyncDbFixture().use { deviceA ->
            SyncDbFixture().use { deviceB ->
                val baselineA = LatteComponentBaseline(File(tempDir, "a"), "ns", "settings", fileSnapshotIO)
                val baselineB = LatteComponentBaseline(File(tempDir, "b"), "ns", "settings", fileSnapshotIO)
                val kinds = setOf(CloudBackupKind.APP_SETTING, CloudBackupKind.EXTENSION_STORE)

                // Device A bootstraps and publishes EXTENSION_STORE first.
                val statusA = syncCloudSettingsOnce(
                    codec = codec,
                    settings = deviceA.settingsLocal(codec),
                    components = server.client(),
                    settingsBaseline = baselineA,
                    namespace = "ns",
                    settingsKinds = kinds,
                    discardStalePending = {},
                    eligible = { true },
                    resolution = null,
                )
                statusA.conflicts shouldBe emptyList()

                // Device B already applied the same normalized store locally (simulating race before retry)
                // without baseline; syncing against Device A's published EXTENSION_STORE converges to AGREE.
                deviceB.mangaDb.extension_storeQueries.upsert(
                    indexUrl = "https://shared.example/repo/repo.json",
                    name = "Shared Store",
                    badgeLabel = "Shared Store",
                    signingKey = "shared-key",
                    contactWebsite = "https://shared.example",
                    contactDiscord = null,
                    isLegacy = true,
                    extensionListUrl = null,
                    iconUrl = null,
                )
                val statusB = syncCloudSettingsOnce(
                    codec = codec,
                    settings = deviceB.settingsLocal(codec),
                    components = server.client(),
                    settingsBaseline = baselineB,
                    namespace = "ns",
                    settingsKinds = kinds,
                    discardStalePending = {},
                    eligible = { true },
                    resolution = null,
                )
                statusB.conflicts shouldBe emptyList()
                val expectedRef = CloudBackupComponentRef(
                    CloudBackupKind.EXTENSION_STORE,
                    codec.extensionStoreKey(Stack.MANGA, "https://shared.example/repo/repo.json"),
                )
                baselineB.read()[expectedRef] shouldBe baselineA.read()[expectedRef]
            }
        }
    }

    private class SyncDbFixture : AutoCloseable {
        val mangaDriver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        val mangaDb = Database(
            mangaDriver,
            chapterAdapter = SqlChapter.Adapter(MemoColumnAdapter),
            historyAdapter = History.Adapter(DateColumnAdapter),
            mangaAdapter = SqlManga.Adapter(
                StringListColumnAdapter,
                MangaUpdateStrategyColumnAdapter,
                MemoColumnAdapter,
            ),
        )
        val mangaHandler = AndroidMangaDatabaseHandler(mangaDb, mangaDriver)
        val animeDriver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        val animeDb = AnimeDatabase(
            animeDriver,
            anime_historyAdapter = SqlAnimeHistory.Adapter(DateColumnAdapter),
            animeAdapter = SqlAnime.Adapter(
                StringListColumnAdapter,
                AnimeUpdateStrategyColumnAdapter,
                FetchTypeColumnAdapter,
            ),
        )
        val animeHandler = AndroidAnimeDatabaseHandler(animeDb, animeDriver)
        private val mangaRepo = MangaExtensionStoreRepositoryImpl(mangaHandler, mockk(relaxed = true))
        private val animeRepo = AnimeExtensionStoreRepositoryImpl(animeHandler, mockk(relaxed = true))
        private val getMangaStore = GetMangaExtensionStore(mangaRepo)
        private val getAnimeStore = GetAnimeExtensionStore(animeRepo)

        init {
            Database.Schema.create(mangaDriver)
            AnimeDatabase.Schema.create(animeDriver)
        }

        suspend fun getMangaStores(): List<ExtensionStore> = getMangaStore.getAll()
        suspend fun getAnimeStores(): List<ExtensionStore> = getAnimeStore.getAll()

        fun settingsLocal(codec: CloudBackupCodec): CloudSettingsLocal {
            val creator = mockk<BackupCreator>()
            coEvery { creator.captureForCloud(any()) } coAnswers {
                Backup(
                    backupMangaExtensionRepo = getMangaStore.getAll().map(backupExtensionStoreMapper),
                    backupAnimeExtensionRepo = getAnimeStore.getAll().map(backupExtensionStoreMapper),
                )
            }
            val prefStore = mockk<PreferenceStore> { every { getAll() } returns emptyMap<String, Any?>() }
            val restorer = mockk<PreferenceRestorer>(relaxed = true)
            return CloudSettingsLocal(
                context = mockk<Context>(relaxed = true),
                codec = codec,
                manga = mangaHandler,
                anime = animeHandler,
                preferenceStore = prefStore,
                getMangaCategories = mockk<GetMangaCategories> { coEvery { await() } returns emptyList() },
                getAnimeCategories = mockk<GetAnimeCategories> { coEvery { await() } returns emptyList() },
                getMangaExtensionStore = getMangaStore,
                getAnimeExtensionStore = getAnimeStore,
                creator = creator,
                preferences = restorer,
            )
        }

        override fun close() {
            mangaDriver.close()
            animeDriver.close()
        }
    }

    private val fileSnapshotIO = object : LatteBaselineSnapshotIO {
        override fun read(file: File): ByteArray? = file.takeIf(File::exists)?.readBytes()
        override fun write(file: File, bytes: ByteArray) {
            file.parentFile?.mkdirs()
            file.writeBytes(bytes)
        }
    }

    private class StoreSyncTestServer {
        data class Entry(val revision: String, val hashes: List<String>, val blocks: List<ByteArray>)

        val remote = linkedMapOf<CloudBackupComponentRef, Entry>()
        private val blobs = ConcurrentHashMap<String, ByteArray>()
        val legacyReadCalls = AtomicInteger()
        private var nextRev = 1L

        fun putComponent(component: CloudBackupComponent) {
            val hash = sha256(component.payload)
            blobs["${component.kind.name}:$hash"] = component.payload
            remote[component.ref] = Entry((nextRev++).toString(), listOf(hash), listOf(component.payload))
        }

        fun client(): LatteBackupComponents {
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                val request: Request = chain.request()
                val body = Json.parseToJsonElement(
                    request.body!!.let { Buffer().also(it::writeTo).readUtf8() },
                ).jsonObject
                when (request.url.encodedPath) {
                    "/v3/backup-components:read" -> {
                        val kinds = body.getValue("kinds").jsonArray.map {
                            CloudBackupKind.valueOf(it.jsonPrimitive.content)
                        }.toSet()
                        if (kinds == setOf(CloudBackupKind.EXTENSION_REPOSITORY)) {
                            legacyReadCalls.incrementAndGet()
                        }
                        jsonResponse(request, handleRead(kinds))
                    }
                    "/v3/backup-components:block" -> {
                        val ref = CloudBackupComponentRef(
                            CloudBackupKind.valueOf(body.string("kind")),
                            body.string("key"),
                        )
                        val bytes = remote.getValue(ref).blocks[body.long("index").toInt()]
                        Response.Builder()
                            .request(request)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(bytes.toResponseBody("application/octet-stream".toMediaType()))
                            .build()
                    }
                    "/v3/backup-components:upload-batch" -> {
                        val uploads = body.getValue("uploads").jsonArray.map { it.jsonObject }
                        uploads.forEach { upload ->
                            val decoded = java.util.Base64.getDecoder().decode(upload.string("bytesBase64"))
                            blobs["${upload.string("kind")}:${upload.string("sha256")}"] = decoded
                        }
                        jsonResponse(
                            request,
                            envelope {
                                put("requestId", body.string("requestId"))
                                put(
                                    "confirmations",
                                    JsonArray(
                                        uploads.map { upload ->
                                            JsonObject(
                                                upload.filterKeys {
                                                    it in setOf("kind", "permissionGeneration", "sha256")
                                                },
                                            )
                                        },
                                    ),
                                )
                            },
                        )
                    }
                    "/v3/backup-components:publish" -> {
                        val rev = (nextRev++).toString()
                        body.getValue("changes").jsonArray.forEach { raw ->
                            val change = raw.jsonObject
                            val ref = CloudBackupComponentRef(
                                CloudBackupKind.valueOf(change.string("kind")),
                                change.string("key"),
                            )
                            val hashes = change.getValue("blocks").jsonArray.map { it.jsonObject.string("sha256") }
                            val blocks = hashes.map { blobs.getValue("${ref.kind.name}:$it") }
                            remote[ref] = Entry(rev, hashes, blocks)
                        }
                        jsonResponse(
                            request,
                            envelope {
                                put("requestId", body.string("requestId"))
                                put("revision", rev)
                            },
                        )
                    }
                    else -> error("Unexpected route: ${request.url.encodedPath}")
                }
            }.build()
            val tokens = object : LatteAccessTokens {
                override suspend fun accessToken(refresh: Boolean) = "fixture"
                override fun invalidate() = Unit
                override fun reportFailure(code: String) = Unit
            }
            val transport = LatteSyncTransport("https://fixture.invalid", tokens, { true }, http)
            val admission = LatteServerAdmission(
                transport,
                "fixture",
                "recovery",
                "https://issuer.invalid",
                "owner",
                { true },
                supportsComponentBatchUploads = true,
                supportsComponentReadPages = true,
                supportsExtensionStore = true,
            )
            return LatteBackupComponents(transport, admission, "install") { true }
        }

        private fun handleRead(kinds: Set<CloudBackupKind>): JsonObject {
            val entries = remote.filterKeys { it.kind in kinds }.entries.toList()
            return envelope {
                put("revision", "cut-$nextRev")
                put("daily", false)
                put("controls", buildJsonObject {})
                put(
                    "stackCuts",
                    JsonArray(
                        Stack.entries.map { stack ->
                            buildJsonObject {
                                put("stack", stack.name)
                                put("scopeId", stack.name)
                                put("collectionId", "col")
                                put("epoch", "epoch")
                                put("dataEpoch", "data")
                                put("privacyGeneration", 0)
                                put("cutRevision", 1)
                            }
                        },
                    ),
                )
                put(
                    "components",
                    JsonArray(
                        entries.map { (ref, version) ->
                            buildJsonObject {
                                put("kind", ref.kind.name)
                                put("key", ref.key)
                                put("revision", version.revision)
                                put("hashes", JsonArray(version.hashes.map(::JsonPrimitive)))
                                put("permissionGeneration", JsonNull)
                            }
                        },
                    ),
                )
                put("nextKey", JsonNull)
            }
        }

        private fun envelope(block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = buildJsonObject {
            put("environment", "fixture")
            put("recoveryGeneration", "recovery")
            block()
        }

        private fun jsonResponse(request: Request, body: JsonObject) = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(body.toString().toResponseBody("application/json".toMediaType()))
            .build()
    }
}
