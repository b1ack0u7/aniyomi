package eu.kanade.tachiyomi.sync.v3

import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupComponentRef
import eu.kanade.tachiyomi.data.backup.cloud.CloudBackupKind
import eu.kanade.tachiyomi.data.backup.cloud.CloudSettingsConflict
import eu.kanade.tachiyomi.data.backup.cloud.CloudSettingsSyncStatus
import eu.kanade.tachiyomi.data.backup.cloud.SettingsTransfer
import eu.kanade.tachiyomi.data.backup.cloud.settingsTransfer
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class LatteSettingsReadGuardTest {
    private val ref = CloudBackupComponentRef(CloudBackupKind.APP_SETTING, "theme")
    private val hash = "a".repeat(64)
    private val changedHash = "b".repeat(64)

    @Test
    fun `manga publication changes the global cut without invalidating an unchanged setting`() = runBlocking<Unit> {
        val components = components(
            page("cut-one", head = 4),
            page("cut-two", head = 9, otherHash = changedHash),
        )
        val observed = components.state(kinds)
        val latest = components.state(kinds)
        (observed.revision != latest.revision) shouldBe true
        requireStableSettingsComponent(ref, observed, latest)
    }

    @Test
    fun `a changed setting is reread and only the new descriptor is applied`() = runBlocking<Unit> {
        val components = components(
            page("cut-one"),
            page("cut-two", settingRevision = "11", settingHash = changedHash),
            page("cut-two", settingRevision = "11", settingHash = changedHash),
            page("cut-three", settingRevision = "11", settingHash = changedHash, head = 9),
        )
        val applied = mutableListOf<List<String>>()
        var captures = 0
        val result = retryCloudSettingsSync({ true }) {
            val observed = components.state(kinds)
            captures++
            requireStableSettingsComponent(ref, observed, components.state(kinds))
            applied += observed.descriptors.getValue(ref).hashes
            CloudSettingsSyncStatus()
        }
        result.retryPending shouldBe false
        captures shouldBe 2
        applied shouldBe listOf(listOf(changedHash))
    }

    @Test
    fun `recaptured local edits turn an automatic apply into review after a retry`() = runBlocking<Unit> {
        var captures = 0
        var applied = false
        val baseline = listOf(hash)
        val result = retryCloudSettingsSync({ true }) {
            val local = if (++captures == 1) baseline else listOf("local-edit")
            when (settingsTransfer(local, listOf(changedHash), baseline, false)) {
                SettingsTransfer.APPLY -> throw CloudSettingsReadChanged()
                SettingsTransfer.REVIEW -> CloudSettingsSyncStatus(
                    listOf(CloudSettingsConflict("new-token", "theme", "local-edit", "cloud-edit")),
                )
                else -> {
                    applied = true
                    CloudSettingsSyncStatus()
                }
            }
        }
        captures shouldBe 2
        applied shouldBe false
        result.conflicts.single().token shouldBe "new-token"
    }

    @Test
    fun `an absent component tombstone or new descriptor revision invalidates the reviewed read`() = runBlocking<Unit> {
        val snapshots = listOf(
            page("one", includeSetting = false),
            page("two", settingHash = null),
            page("three", settingHash = null, settingRevision = "12"),
            page("four"),
            page("five", settingRevision = "13"),
        ).map { components(it).state(kinds) }
        for ((before, after) in snapshots.zipWithNext()) {
            assertThrows(CloudSettingsReadChanged::class.java) { requireStableSettingsComponent(ref, before, after) }
        }
    }

    @Test
    fun `stack epoch and privacy changes do not invalidate non-stack settings while stack components fail closed`() =
        runBlocking<Unit> {
            val observed = components(page("one")).state(kinds)
            for (latest in listOf(page("two", epoch = "new-epoch"), page("two", privacy = 2))) {
                val latestState = components(latest).state(kinds)
                requireStableSettingsComponent(ref, observed, latestState)

                val stackRef = CloudBackupComponentRef(CloudBackupKind.MANGA_ENTRY, "entry-1")
                var attempts = 0
                val failure = runCatching {
                    retryCloudSettingsSync({ true }) {
                        attempts++
                        requireStableSettingsComponent(stackRef, observed, latestState)
                        CloudSettingsSyncStatus()
                    }
                }.exceptionOrNull() as LatteSyncFailure
                failure.code shouldBe "privacy-changed"
                attempts shouldBe 1
            }
        }

    @Test
    fun `a changed recovery fence is rejected by admission before any apply`() = runBlocking<Unit> {
        val changed = JsonObject(page("new-cut") + ("recoveryGeneration" to JsonPrimitive("other-generation")))
        var attempts = 0
        val failure = runCatching {
            retryCloudSettingsSync({ true }) {
                attempts++
                components(changed).state(kinds)
                CloudSettingsSyncStatus()
            }
        }.exceptionOrNull() as LatteSyncFailure
        failure.code shouldBe "generation-changed"
        attempts shouldBe 1
    }

    @Test
    fun `continuous relevant changes stop after three attempts without reporting success`() = runBlocking<Unit> {
        var attempts = 0
        val result = retryCloudSettingsSync({ true }) {
            attempts++
            throw CloudSettingsReadChanged()
        }
        attempts shouldBe 3
        result.retryPending shouldBe true
        result.checked shouldBe false
        result.failed shouldBe false
    }

    @Test
    fun `cancellation and an obsolete session do not consume further attempts`() = runBlocking<Unit> {
        var attempts = 0
        val cancelled = runCatching {
            retryCloudSettingsSync({ true }) {
                attempts++
                throw CancellationException()
            }
        }.exceptionOrNull()
        (cancelled is CancellationException) shouldBe true
        attempts shouldBe 1
        var current = true
        val obsolete = runCatching {
            retryCloudSettingsSync({ current }) {
                current = false
                throw CloudSettingsReadChanged()
            }
        }.exceptionOrNull()
        (obsolete is IllegalStateException) shouldBe true
    }

    private fun components(vararg pages: JsonObject): LatteBackupComponents {
        var next = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = request.body?.let { Buffer().also(it::writeTo).readUtf8() }
            val reply = when (request.url.encodedPath) {
                "/v3/backup-components:read" -> {
                    val input = Json.parseToJsonElement(requireNotNull(body)).jsonObject
                    input.getValue("kinds").jsonArray.toSet() shouldBe kinds.map { JsonPrimitive(it.name) }.toSet()
                    pages[next++]
                }
                else -> error("Unexpected route")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("fixture").code(200)
                .body(reply.toString().toResponseBody("application/json".toMediaType())).build()
        }.build()
        val tokens = object : LatteAccessTokens {
            override suspend fun accessToken(refresh: Boolean) = "controlled-fixture"
            override fun invalidate() = Unit
            override fun reportFailure(code: String) = Unit
        }
        val transport = LatteSyncTransport("https://fixture.invalid", tokens, { true }, client)
        val admission =
            LatteServerAdmission(transport, "fixture", "generation", "https://issuer.invalid", "owner", { true })
        return LatteBackupComponents(transport, admission, "phone") { true }
    }

    private fun page(
        revision: String,
        settingRevision: String = "10",
        settingHash: String? = hash,
        includeSetting: Boolean = true,
        otherHash: String = hash,
        head: Long = 4,
        epoch: String = "epoch",
        privacy: Long = 1,
    ): JsonObject = buildJsonObject {
        put("environment", "fixture")
        put("recoveryGeneration", "generation")
        put("revision", revision)
        put("daily", false)
        put("controls", buildJsonObject {})
        put(
            "stackCuts",
            JsonArray(
                listOf("ANIME", "MANGA").map { stack ->
                    buildJsonObject {
                        put("stack", stack)
                        put("scopeId", "scope-$stack")
                        put("collectionId", "collection")
                        put("epoch", epoch)
                        put("dataEpoch", "data-epoch")
                        put("privacyGeneration", privacy)
                        put("cutRevision", head)
                    }
                },
            ),
        )
        put(
            "components",
            JsonArray(
                buildList {
                    if (includeSetting) add(descriptor("theme", settingRevision, settingHash))
                    add(descriptor("unrelated", revision, otherHash))
                },
            ),
        )
    }

    private fun descriptor(key: String, revision: String, hash: String?) = buildJsonObject {
        put("kind", "APP_SETTING")
        put("key", key)
        put("revision", revision)
        put("hashes", JsonArray(hash?.let { listOf(JsonPrimitive(it)) }.orEmpty()))
        put("permissionGeneration", JsonNull)
    }

    companion object {
        private val kinds = setOf(CloudBackupKind.APP_SETTING, CloudBackupKind.EXTENSION_STORE)
    }
}
