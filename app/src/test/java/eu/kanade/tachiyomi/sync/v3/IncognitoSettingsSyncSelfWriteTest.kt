package eu.kanade.tachiyomi.sync.v3

import android.content.Context
import aniyomi.domain.sync.causal.ContentPrivacyBoundary
import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupCodec
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupComponent
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupComponentRef
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupKind
import eu.kanade.tachiyomi.data.backup.cloud.ref
import eu.kanade.tachiyomi.data.backup.create.BackupCreator
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.StringPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.StringSetPreferenceValue
import eu.kanade.tachiyomi.data.backup.restore.restorers.PreferenceRestorer
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.ExperimentalSerializationApi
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
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.preference.PreferenceStore
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalSerializationApi::class)
class IncognitoSettingsSyncSelfWriteTest {

    @Test
    fun `self-originated write of incognito extensions re-anchors generation without aborting syncSettingsOnce`(
        @TempDir tempDir: File,
    ) = runBlocking<Unit> {
        val codec = CloudBackupCodec(ProtoBuf)
        val key = SourcePreferences.INCOGNITO_MANGA_EXTENSIONS
        val remotePref = BackupPreference(key, StringSetPreferenceValue(linkedSetOf("pkg.a", "pkg.b")))
        val remoteComponent = codec.encodeSharedSettings(Backup(backupPreferences = listOf(remotePref))).single()
        val server = SingleSettingServer().apply { putComponent(remoteComponent) }

        val stored = mutableMapOf<String, Any?>()
        val settingsLocal = fakeSettingsLocal(codec, stored) { prefKey, incoming ->
            ContentPrivacyBoundary.change {
                stored[prefKey] = (incoming?.value as? StringSetPreferenceValue)?.value
                true
            }
        }
        val baseline = LatteComponentBaseline(tempDir, "ns", "settings", fileSnapshotIO)

        var operationPrivacyGeneration = ContentPrivacyBoundary.generation
        val eligible = {
            ContentPrivacyBoundary.generation == operationPrivacyGeneration && !ContentPrivacyBoundary.isChanging
        }

        val status = syncCloudSettingsOnce(
            codec = codec,
            settings = settingsLocal,
            components = server.client(),
            settingsBaseline = baseline,
            namespace = "ns",
            settingsKinds = setOf(CloudBackupKind.APP_SETTING, CloudBackupKind.EXTENSION_STORE),
            discardStalePending = {},
            eligible = eligible,
            resolution = null,
            onSelfPrivacyWrite = { before, after ->
                if (operationPrivacyGeneration == before && ContentPrivacyBoundary.generation == after) {
                    operationPrivacyGeneration = after
                }
            },
        )

        status.conflicts shouldBe emptyList()
        stored[key] shouldBe setOf("pkg.a", "pkg.b")
        eligible() shouldBe true
        baseline.read()[remoteComponent.ref] shouldBe listOf(sha256(remoteComponent.payload))
    }

    @Test
    fun `external concurrent privacy change during incognito extension apply still aborts syncSettingsOnce`(
        @TempDir tempDir: File,
    ) = runBlocking<Unit> {
        val codec = CloudBackupCodec(ProtoBuf)
        val key = SourcePreferences.INCOGNITO_ANIME_EXTENSIONS
        val remotePref = BackupPreference(key, StringSetPreferenceValue(setOf("pkg.anime")))
        val remoteComponent = codec.encodeSharedSettings(Backup(backupPreferences = listOf(remotePref))).single()
        val server = SingleSettingServer().apply { putComponent(remoteComponent) }

        val stored = mutableMapOf<String, Any?>()
        val settingsLocal = fakeSettingsLocal(codec, stored) { prefKey, incoming ->
            ContentPrivacyBoundary.change {
                stored[prefKey] = (incoming?.value as? StringSetPreferenceValue)?.value
                // Simulate an unrelated concurrent privacy toggle bumping generation beyond +2.
                ContentPrivacyBoundary.invalidate()
                true
            }
        }
        val baseline = LatteComponentBaseline(tempDir, "ns", "settings", fileSnapshotIO)

        var operationPrivacyGeneration = ContentPrivacyBoundary.generation
        val eligible = {
            ContentPrivacyBoundary.generation == operationPrivacyGeneration && !ContentPrivacyBoundary.isChanging
        }

        assertThrows(Exception::class.java) {
            runBlocking {
                syncCloudSettingsOnce(
                    codec = codec,
                    settings = settingsLocal,
                    components = server.client(),
                    settingsBaseline = baseline,
                    namespace = "ns",
                    settingsKinds = setOf(CloudBackupKind.APP_SETTING, CloudBackupKind.EXTENSION_STORE),
                    discardStalePending = {},
                    eligible = eligible,
                    resolution = null,
                    onSelfPrivacyWrite = { before, after ->
                        if (after == before + 2L &&
                            operationPrivacyGeneration == before &&
                            ContentPrivacyBoundary.generation == after &&
                            !ContentPrivacyBoundary.isChanging
                        ) {
                            operationPrivacyGeneration = after
                        }
                    },
                )
            }
        }
        eligible() shouldBe false
    }

    @Test
    fun `external privacy toggle during null to emptySet no-op apply is not re-anchored and aborts sync`(
        @TempDir tempDir: File,
    ) = runBlocking<Unit> {
        val codec = CloudBackupCodec(ProtoBuf)
        val key = SourcePreferences.INCOGNITO_MANGA_EXTENSIONS
        val remotePref = BackupPreference(key, StringSetPreferenceValue(emptySet()))
        val remoteComponent = codec.encodeSharedSettings(Backup(backupPreferences = listOf(remotePref))).single()
        val server = SingleSettingServer().apply { putComponent(remoteComponent) }

        val stored = mutableMapOf<String, Any?>()
        val settingsLocal = fakeSettingsLocal(codec, stored) { prefKey, incoming ->
            // Simulate PreferenceRestorer skipping ContentPrivacyBoundary.change for null -> emptySet(),
            // while an unrelated external privacy toggle runs concurrently (+2).
            stored[prefKey] = (incoming?.value as? StringSetPreferenceValue)?.value
            ContentPrivacyBoundary.change {}
            true
        }
        val baseline = LatteComponentBaseline(tempDir, "ns", "settings", fileSnapshotIO)

        var operationPrivacyGeneration = ContentPrivacyBoundary.generation
        var reanchorCalls = 0
        val eligible = {
            ContentPrivacyBoundary.generation == operationPrivacyGeneration && !ContentPrivacyBoundary.isChanging
        }

        assertThrows(Exception::class.java) {
            runBlocking {
                syncCloudSettingsOnce(
                    codec = codec,
                    settings = settingsLocal,
                    components = server.client(),
                    settingsBaseline = baseline,
                    namespace = "ns",
                    settingsKinds = setOf(CloudBackupKind.APP_SETTING, CloudBackupKind.EXTENSION_STORE),
                    discardStalePending = {},
                    eligible = eligible,
                    resolution = null,
                    onSelfPrivacyWrite = { before, after ->
                        reanchorCalls++
                        if (after == before + 2L &&
                            operationPrivacyGeneration == before &&
                            ContentPrivacyBoundary.generation == after &&
                            !ContentPrivacyBoundary.isChanging
                        ) {
                            operationPrivacyGeneration = after
                        }
                    },
                )
            }
        }
        reanchorCalls shouldBe 0
        eligible() shouldBe false
    }

    @Test
    fun `server privacy-changed during syncCloudSettingsOnce is treated as retryable CloudSettingsReadChanged`(
        @TempDir tempDir: File,
    ) = runBlocking<Unit> {
        val codec = CloudBackupCodec(ProtoBuf)
        val server = SingleSettingServer().apply { failFirstReadWithPrivacyChanged = true }
        val settingsLocal = fakeSettingsLocal(codec, mutableMapOf()) { _, _ -> true }
        val baseline = LatteComponentBaseline(tempDir, "ns", "settings", fileSnapshotIO)

        val result = retryCloudSettingsSync({ true }) {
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
            )
        }

        result.retryPending shouldBe false
        result.failed shouldBe false
        server.settingsReadCalls.get() shouldBe 2
        server.readCalls.get() shouldBe 3
    }

    @Test
    fun `bootstrapIncognitoExtensionsOnce applies remote flags on clean device and protects union on conflict`(
        @TempDir tempDir: File,
    ) = runBlocking<Unit> {
        val codec = CloudBackupCodec(ProtoBuf)
        val mangaKey = SourcePreferences.INCOGNITO_MANGA_EXTENSIONS
        val animeKey = SourcePreferences.INCOGNITO_ANIME_EXTENSIONS
        val remoteManga = codec.encodeSharedSettings(
            Backup(
                backupPreferences = listOf(
                    BackupPreference(mangaKey, StringSetPreferenceValue(setOf("pkg.cloud"))),
                ),
            ),
        ).single()
        val remoteAnime = codec.encodeSharedSettings(
            Backup(backupPreferences = listOf(BackupPreference(animeKey, StringSetPreferenceValue(setOf("pkg.a"))))),
        ).single()
        val server = SingleSettingServer().apply {
            putComponent(remoteManga)
            putComponent(remoteAnime)
        }

        val stored = mutableMapOf<String, Any?>(
            animeKey to setOf("pkg.local"),
        )
        val settingsLocal = fakeSettingsLocal(codec, stored) { prefKey, incoming ->
            ContentPrivacyBoundary.change {
                stored[prefKey] = (incoming?.value as? StringSetPreferenceValue)?.value
                true
            }
        }
        val baseline = LatteComponentBaseline(tempDir, "ns", "settings", fileSnapshotIO)
        var operationPrivacyGeneration = ContentPrivacyBoundary.generation
        val eligible = {
            ContentPrivacyBoundary.generation == operationPrivacyGeneration && !ContentPrivacyBoundary.isChanging
        }

        bootstrapIncognitoExtensionsOnce(
            codec = codec,
            settings = settingsLocal,
            components = server.client(),
            settingsBaseline = baseline,
            eligible = eligible,
            onSelfPrivacyWrite = { before, after ->
                if (operationPrivacyGeneration == before && ContentPrivacyBoundary.generation == after) {
                    operationPrivacyGeneration = after
                }
            },
        )

        stored[mangaKey] shouldBe setOf("pkg.cloud")
        stored[animeKey] shouldBe setOf("pkg.a", "pkg.local")
        eligible() shouldBe true
        baseline.read()[remoteManga.ref] shouldBe listOf(sha256(remoteManga.payload))
        baseline.read()[remoteAnime.ref] shouldBe null
    }

    @Test
    fun `describe preserves full untruncated package list for 6+ long incognito extension names`() {
        val codec = CloudBackupCodec(ProtoBuf)
        val settingsLocal = fakeSettingsLocal(codec, mutableMapOf()) { _, _ -> true }
        val longPackages = listOf(
            "eu.kanade.tachiyomi.animeextension.en.animepahe",
            "eu.kanade.tachiyomi.animeextension.en.kickassanime",
            "eu.kanade.tachiyomi.animeextension.es.animeav1",
            "eu.kanade.tachiyomi.animeextension.es.animejl",
            "eu.kanade.tachiyomi.animeextension.es.jkanime",
            "eu.kanade.tachiyomi.animeextension.en.hianime",
            "eu.kanade.tachiyomi.animeextension.en.gogoanime",
        )
        val expectedJoined = longPackages.sorted().joinToString(", ")
        (expectedJoined.length > 300) shouldBe true

        for (key in listOf(
            SourcePreferences.INCOGNITO_ANIME_EXTENSIONS,
            SourcePreferences.INCOGNITO_MANGA_EXTENSIONS,
        )) {
            val backup = Backup(
                backupPreferences = listOf(BackupPreference(key, StringSetPreferenceValue(longPackages.toSet()))),
            )
            val (describedKey, describedValue) = settingsLocal.describe(backup)
            describedKey shouldBe key
            describedValue shouldBe expectedJoined
        }

        val longOther = Backup(
            backupPreferences = listOf(BackupPreference("pref_custom_note", StringPreferenceValue("x".repeat(260)))),
        )
        settingsLocal.describe(longOther).second.length shouldBe 200
    }

    private fun fakeSettingsLocal(
        codec: CloudBackupCodec,
        stored: MutableMap<String, Any?>,
        onSync: (String, BackupPreference?) -> Boolean,
    ): CloudSettingsLocal {
        val context = mockk<Context>(relaxed = true)
        val creator = mockk<BackupCreator>()
        coEvery { creator.captureForCloud(any()) } answers {
            Backup(
                backupPreferences = stored.entries.mapNotNull { (k, v) ->
                    @Suppress("UNCHECKED_CAST")
                    (v as? Set<String>)?.let { BackupPreference(k, StringSetPreferenceValue(it.toSortedSet())) }
                },
            )
        }
        val prefStore = mockk<PreferenceStore> {
            every { getAll() } answers { stored.toMap() }
        }
        val restorer = mockk<PreferenceRestorer> {
            every { syncPublicSetting(any(), any(), any(), any()) } answers {
                onSync(firstArg(), thirdArg())
            }
            every { scheduleTasks() } returns emptyList()
        }
        return CloudSettingsLocal(
            context = context,
            codec = codec,
            manga = mockk(relaxed = true),
            anime = mockk(relaxed = true),
            preferenceStore = prefStore,
            getMangaCategories = mockk { coEvery { await() } returns emptyList() },
            getAnimeCategories = mockk { coEvery { await() } returns emptyList() },
            getMangaExtensionStore = mockk(relaxed = true),
            getAnimeExtensionStore = mockk(relaxed = true),
            creator = creator,
            preferences = restorer,
        )
    }

    private val fileSnapshotIO = object : LatteBaselineSnapshotIO {
        override fun read(file: File): ByteArray? = file.takeIf(File::exists)?.readBytes()
        override fun write(file: File, bytes: ByteArray) {
            file.parentFile?.mkdirs()
            file.writeBytes(bytes)
        }
    }

    private class SingleSettingServer {
        data class Entry(val revision: String, val hashes: List<String>, val blocks: List<ByteArray>)

        val remote = linkedMapOf<CloudBackupComponentRef, Entry>()
        private val blobs = ConcurrentHashMap<String, ByteArray>()
        val readCalls = AtomicInteger()
        val settingsReadCalls = AtomicInteger()
        var failFirstReadWithPrivacyChanged = false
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
                        val call = readCalls.incrementAndGet()
                        val kinds = body.getValue("kinds").jsonArray.map {
                            CloudBackupKind.valueOf(it.jsonPrimitive.content)
                        }.toSet()
                        if (kinds != setOf(CloudBackupKind.EXTENSION_REPOSITORY)) {
                            settingsReadCalls.incrementAndGet()
                        }
                        if (failFirstReadWithPrivacyChanged && call == 1) {
                            Response.Builder()
                                .request(request)
                                .protocol(Protocol.HTTP_1_1)
                                .code(409)
                                .message("Conflict")
                                .body(
                                    buildJsonObject {
                                        put("code", "privacy-changed")
                                    }.toString().toResponseBody("application/json".toMediaType()),
                                )
                                .build()
                        } else {
                            jsonResponse(request, handleRead(body, call))
                        }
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
            )
            return LatteBackupComponents(transport, admission, "install") { true }
        }

        private fun handleRead(body: JsonObject, revisionNum: Int): JsonObject {
            val kinds = body.getValue("kinds").jsonArray.map {
                CloudBackupKind.valueOf(it.jsonPrimitive.content)
            }.toSet()
            val entries = remote.filterKeys { it.kind in kinds }.entries.toList()
            return buildJsonObject {
                put("environment", "fixture")
                put("recoveryGeneration", "recovery")
                put("revision", "cut-$revisionNum")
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

        private fun jsonResponse(request: Request, body: JsonObject) = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(body.toString().toResponseBody("application/json".toMediaType()))
            .build()
    }
}
