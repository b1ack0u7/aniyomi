package eu.kanade.tachiyomi.sync.v3

import android.content.Context
import aniyomi.domain.sync.causal.Stack
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupCodec
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupComponent
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupComponentRef
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupKind
import eu.kanade.tachiyomi.data.backup.cloud.ref
import eu.kanade.tachiyomi.data.backup.create.BackupCreator
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.StringPreferenceValue
import eu.kanade.tachiyomi.data.backup.restore.restorers.PreferenceRestorer
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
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
import tachiyomi.data.handlers.anime.AnimeDatabaseHandler
import tachiyomi.data.handlers.manga.MangaDatabaseHandler
import tachiyomi.domain.category.anime.interactor.GetAnimeCategories
import tachiyomi.domain.category.manga.interactor.GetMangaCategories
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalSerializationApi::class)
class LatteCloudSettingsSyncBatchTest {
    @Test
    fun `syncCloudSettingsOnce batches component state revalidation and targets single preference on publish`(
        @TempDir tempDir: File,
    ) = runBlocking<Unit> {
        val codec = CloudBackupCodec(ProtoBuf)
        val publishCount = 8
        val applyCount = 12
        val reviewCount = 2

        val localPrefs = (0 until publishCount).map {
            BackupPreference("publish_key_$it", StringPreferenceValue("local-$it"))
        } + (0 until reviewCount).map {
            BackupPreference("review_key_$it", StringPreferenceValue("device-review-$it"))
        }
        val preferenceValues = localPrefs.associate {
            it.key to (it.value as StringPreferenceValue).value
        }.toMutableMap()

        val remoteApplyComponents = (0 until applyCount).map { index ->
            val pref = BackupPreference("apply_key_$index", StringPreferenceValue("cloud-$index"))
            codec.encodeSharedSettings(Backup(backupPreferences = listOf(pref))).single() to pref
        }
        val remoteReviewComponents = (0 until reviewCount).map { index ->
            val pref = BackupPreference("review_key_$index", StringPreferenceValue("cloud-review-$index"))
            codec.encodeSharedSettings(Backup(backupPreferences = listOf(pref))).single() to pref
        }

        val server = SettingsBatchServer()
        (remoteApplyComponents + remoteReviewComponents).forEach { (component, _) ->
            server.putComponent(component)
        }

        val context = mockk<Context>(relaxed = true)
        val creator = mockk<BackupCreator>()
        coEvery { creator.captureForCloud(any()) } answers {
            Backup(
                backupPreferences = preferenceValues.entries.map { (k, v) ->
                    BackupPreference(k, StringPreferenceValue(v))
                },
            )
        }
        val prefStore = mockk<PreferenceStore>()
        every { prefStore.getAll() } answers { preferenceValues.toMap() }
        val restorer = mockk<PreferenceRestorer>()
        every { restorer.syncPublicSetting(any(), any(), any(), any()) } answers {
            val key = firstArg<String>()
            val incoming = thirdArg<BackupPreference?>()
            if (incoming != null) {
                preferenceValues[key] = (incoming.value as StringPreferenceValue).value
            }
            true
        }
        every { restorer.scheduleTasks() } returns emptyList()

        val settingsLocal = CloudSettingsLocal(
            context = context,
            codec = codec,
            manga = mockk<MangaDatabaseHandler>(relaxed = true),
            anime = mockk<AnimeDatabaseHandler>(relaxed = true),
            preferenceStore = prefStore,
            getMangaCategories = mockk<GetMangaCategories> { coEvery { await() } returns emptyList() },
            getAnimeCategories = mockk<GetAnimeCategories> { coEvery { await() } returns emptyList() },
            getMangaExtensionStore = mockk(relaxed = true),
            getAnimeExtensionStore = mockk(relaxed = true),
            creator = creator,
            preferences = restorer,
        )
        val journalAppends = AtomicInteger()
        val baseline = LatteComponentBaseline(tempDir, "ns", "settings", fileSnapshotIO) { kind, _ ->
            if (kind == "journal") journalAppends.incrementAndGet()
        }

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

        // Only 2 settings /v3/backup-components:read calls: 1 initial inventory + 1 batched revalidate for 12 APPLYs!
        server.settingsReadCalls.get() shouldBe 2
        // Plus 1 one-time read-only legacy EXTENSION_REPOSITORY bootstrap probe since local & remote stores are empty.
        server.legacyReadCalls.get() shouldBe 1
        // All 8 published settings coalesce into a single upload-batch + publish pair instead of 16 POSTs!
        server.uploadBatchCalls.get() shouldBe 1
        server.publishCalls.get() shouldBe 1
        // Baseline journal is appended once per batch/phase instead of once per setting (1 publish + 1 apply).
        journalAppends.get() shouldBe 2
        // BackupCreator.captureForCloud() is called only ONCE per pass (never N times inside the PUBLISH loop)!
        coVerify(exactly = 1) { creator.captureForCloud(any()) }
        // A-05: PreferenceStore.getAll() is snapshotted ONCE per publish verification pass (not N times)!
        verify(exactly = 1) { prefStore.getAll() }
        // #34: WorkManager scheduleTasks() runs ONCE for all 12 applied preferences instead of 12 times.
        verify(exactly = 1) { restorer.scheduleTasks() }

        status.conflicts.map { it.label } shouldContainExactly listOf("review_key_0", "review_key_1")
        (0 until applyCount).forEach { index ->
            preferenceValues["apply_key_$index"] shouldBe "cloud-$index"
        }
        (0 until publishCount).forEach { index ->
            val ref = CloudBackupComponentRef(CloudBackupKind.APP_SETTING, codec.appSettingKey("publish_key_$index"))
            server.remote[ref].shouldNotBeNull()
        }
    }

    @Test
    fun `batched revalidation still throws CloudSettingsReadChanged when an apply descriptor changes remotely`(
        @TempDir tempDir: File,
    ) {
        val codec = CloudBackupCodec(ProtoBuf)
        val remotePref = BackupPreference("apply_changed", StringPreferenceValue("cloud-v1"))
        val component = codec.encodeSharedSettings(Backup(backupPreferences = listOf(remotePref))).single()

        val server = SettingsBatchServer()
        server.putComponent(component)
        server.onSecondRead = {
            val updated = codec.encodeSharedSettings(
                Backup(
                    backupPreferences = listOf(BackupPreference("apply_changed", StringPreferenceValue("cloud-v2"))),
                ),
            ).single()
            server.putComponent(updated)
        }

        val context = mockk<Context>(relaxed = true)
        val creator = mockk<BackupCreator>()
        coEvery { creator.captureForCloud(any()) } returns Backup()
        val prefStore = mockk<PreferenceStore> { every { getAll() } returns emptyMap<String, Any>() }
        val restorer = mockk<PreferenceRestorer>(relaxed = true)

        val settingsLocal = CloudSettingsLocal(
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
        val baseline = LatteComponentBaseline(tempDir, "ns", "settings", fileSnapshotIO)

        assertThrows(CloudSettingsReadChanged::class.java) {
            runBlocking {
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
        }
    }

    @Test
    fun `syncCloudSettingsOnce splits publishes above 128 components across batches and refreshes readRevision`(
        @TempDir tempDir: File,
    ) = runBlocking<Unit> {
        val codec = CloudBackupCodec(ProtoBuf)
        val publishCount = 135
        val preferenceValues = (0 until publishCount).associate {
            "bulk_key_$it" to "value-$it"
        }.toMutableMap()
        val server = SettingsBatchServer()
        val context = mockk<Context>(relaxed = true)
        val creator = mockk<BackupCreator>()
        coEvery { creator.captureForCloud(any()) } answers {
            Backup(
                backupPreferences = preferenceValues.entries.map { (k, v) ->
                    BackupPreference(k, StringPreferenceValue(v))
                },
            )
        }
        val prefStore = mockk<PreferenceStore> { every { getAll() } answers { preferenceValues.toMap() } }
        val restorer = mockk<PreferenceRestorer>(relaxed = true)
        val settingsLocal = CloudSettingsLocal(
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
        val baseline = LatteComponentBaseline(tempDir, "ns", "settings", fileSnapshotIO)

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

        server.publishCalls.get() shouldBe 2
        server.settingsReadCalls.get() shouldBe 2
        server.legacyReadCalls.get() shouldBe 1
        server.remote.size shouldBe publishCount
    }

    private val fileSnapshotIO = object : LatteBaselineSnapshotIO {
        override fun read(file: File): ByteArray? = file.takeIf(File::exists)?.readBytes()
        override fun write(file: File, bytes: ByteArray) {
            file.parentFile?.mkdirs()
            file.writeBytes(bytes)
        }
    }

    private class SettingsBatchServer {
        data class Entry(val revision: String, val hashes: List<String>, val blocks: List<ByteArray>)

        val remote = linkedMapOf<CloudBackupComponentRef, Entry>()
        private val blobs = ConcurrentHashMap<String, ByteArray>()
        val readCalls = AtomicInteger()
        val settingsReadCalls = AtomicInteger()
        val legacyReadCalls = AtomicInteger()
        val uploadBatchCalls = AtomicInteger()
        val publishCalls = AtomicInteger()
        private var nextRev = 1L
        var onSecondRead: (() -> Unit)? = null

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
                        val count = readCalls.incrementAndGet()
                        val kinds = body.getValue("kinds").jsonArray.map {
                            CloudBackupKind.valueOf(it.jsonPrimitive.content)
                        }.toSet()
                        if (kinds == setOf(CloudBackupKind.EXTENSION_REPOSITORY)) {
                            legacyReadCalls.incrementAndGet()
                        } else {
                            val settingsCount = settingsReadCalls.incrementAndGet()
                            if (settingsCount == 2) onSecondRead?.invoke()
                        }
                        jsonResponse(request, handleRead(body, count))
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
                        uploadBatchCalls.incrementAndGet()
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
                                                    it in
                                                        setOf("kind", "permissionGeneration", "sha256")
                                                },
                                            )
                                        },
                                    ),
                                )
                            },
                        )
                    }
                    "/v3/backup-components:publish" -> {
                        publishCalls.incrementAndGet()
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
            )
            return LatteBackupComponents(transport, admission, "install") { true }
        }

        private fun handleRead(body: JsonObject, revisionNum: Int): JsonObject {
            val kinds = body.getValue("kinds").jsonArray.map {
                CloudBackupKind.valueOf(it.jsonPrimitive.content)
            }.toSet()
            val entries = remote.filterKeys { it.kind in kinds }.entries.toList()
            return envelope {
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

    @Test
    fun `syncCloudSettingsOnce still calls scheduleTasks once in finally when mid-batch apply fails`(
        @TempDir tempDir: File,
    ) = runBlocking<Unit> {
        val codec = CloudBackupCodec(ProtoBuf)
        val server = SettingsBatchServer()
        (0 until 3).forEach { index ->
            val pref = BackupPreference("batch_fail_key_$index", StringPreferenceValue("cloud-$index"))
            server.putComponent(codec.encodeSharedSettings(Backup(backupPreferences = listOf(pref))).single())
        }
        val creator = mockk<BackupCreator>()
        coEvery { creator.captureForCloud(any()) } returns Backup()
        val prefStore = mockk<PreferenceStore> { every { getAll() } returns emptyMap<String, Any>() }
        val applyCalls = AtomicInteger(0)
        val restorer = mockk<PreferenceRestorer>()
        every { restorer.syncPublicSetting(any(), any(), any(), any()) } answers {
            if (applyCalls.incrementAndGet() == 2) error("Injected mid-batch preference failure")
            true
        }
        every { restorer.scheduleTasks() } returns emptyList()

        val settingsLocal = CloudSettingsLocal(
            context = mockk(relaxed = true),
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
        val baseline = LatteComponentBaseline(tempDir, "ns", "settings", fileSnapshotIO)

        runCatching {
            syncCloudSettingsOnce(
                codec = codec,
                settings = settingsLocal,
                components = server.client(),
                settingsBaseline = baseline,
                namespace = "ns",
                settingsKinds = setOf(CloudBackupKind.APP_SETTING),
                discardStalePending = {},
                eligible = { true },
                resolution = null,
            )
        }.isFailure shouldBe true

        // First preference succeeded before the second failed -> finally still rescheduled tasks once.
        verify(exactly = 1) { restorer.scheduleTasks() }

        // Direct single-item apply keeps default scheduleTasks = true for conflict resolution callers.
        val singlePref = BackupPreference("direct_apply_key", StringPreferenceValue("v1"))
        val singleApplied = settingsLocal.apply(
            snapshot = Backup(),
            previous = null,
            incoming = Backup(backupPreferences = listOf(singlePref)),
            isCurrent = { true },
        )
        singleApplied shouldBe true
        verify(exactly = 2) { restorer.scheduleTasks() }
    }
}
