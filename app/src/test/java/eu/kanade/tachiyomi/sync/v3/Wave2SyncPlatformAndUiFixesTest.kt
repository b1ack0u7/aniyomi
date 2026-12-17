package eu.kanade.tachiyomi.sync.v3

import android.content.Context
import aniyomi.domain.sync.causal.Field
import aniyomi.domain.sync.causal.IncorporationEntry
import aniyomi.domain.sync.causal.LocalIncorporationPreview
import aniyomi.domain.sync.causal.Stack
import aniyomi.domain.sync.causal.SyncDiscrepancy
import aniyomi.domain.sync.causal.SyncDiscrepancySource
import aniyomi.domain.sync.causal.SyncDisplayValue
import aniyomi.domain.sync.causal.SyncScope
import eu.kanade.domain.sync.LibrarySyncV3Platform
import eu.kanade.tachiyomi.ui.sync.IncorporationPreviewSummaryCounts
import eu.kanade.tachiyomi.ui.sync.summarizeIncorporationPreview
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class Wave2SyncPlatformAndUiFixesTest {
    @Test
    fun `cleanupStartupCacheDirectory removes only snapshot and backup-read temp artifacts`(
        @TempDir cacheDir: File,
    ) = runBlocking<Unit> {
        val snapshotDir = File(cacheDir, "latte-sync-v3-snapshots/run-1").apply { mkdirs() }
        val snapshotChunk = File(snapshotDir, "0.block").apply { writeText("chunk") }
        val backupTemp = File(cacheDir, "latte-backup-read-12345.tachibk").apply { writeText("tmp") }
        val unrelated = File(cacheDir, "coil-image-cache.bin").apply { writeText("keep") }

        LibrarySyncV3Platform.cleanupStartupCacheDirectory(cacheDir)

        snapshotChunk.exists() shouldBe false
        File(cacheDir, "latte-sync-v3-snapshots").exists() shouldBe false
        backupTemp.exists() shouldBe false
        unrelated.exists() shouldBe true

        // When prepare() was not invoked (e.g. unit test), awaitStartupCacheCleanup returns immediately.
        LibrarySyncV3Platform.awaitStartupCacheCleanup()
    }

    @Test
    fun `hasResumableSessionState stays false without synchronous store read until preload runs on IO`(
        @TempDir tempDir: File,
    ) = runBlocking<Unit> {
        val readCalls = AtomicInteger(0)
        val store = object : LatteCredentialPersistence {
            var current: JsonObject? = buildJsonObject {
                put("installationId", "install-1")
                put("refreshToken", "refresh-token-value")
                put("accessToken", "access-token-value")
                put("expiresAt", System.currentTimeMillis() / 1000 + 3600)
            }

            override fun read(): JsonObject? {
                readCalls.incrementAndGet()
                return current
            }

            override fun write(value: JsonObject) {
                current = value
            }
        }
        val context = mockk<Context>(relaxed = true)
        every { context.noBackupFilesDir } returns tempDir
        every { context.cacheDir } returns tempDir
        every { context.packageName } returns "xyz.b1ack0u7.aniyomi.mi.dev"
        val config = LatteSyncConfiguration(
            origin = "https://127.0.0.1:18443",
            issuer = "https://cognito-idp.localhost:18444/local-f0",
            clientId = "localf0client000000000001",
            loginOrigin = "https://127.0.0.1:18444/",
            scopes = setOf("latte-local-sync/sync.read", "latte-local-sync/sync.write", "openid"),
        )
        val account = LatteSyncAccount(context, config, store, OkHttpClient())

        // Reading StateFlow value on UI thread must NOT synchronously hit Keystore/disk.
        account.hasResumableSessionState.value shouldBe false
        readCalls.get() shouldBe 0

        account.preload()
        readCalls.get() shouldBe 1
        account.hasResumableSessionState.value shouldBe true

        account.disconnect()
        account.hasResumableSessionState.value shouldBe false
    }

    @ParameterizedTest
    @EnumSource(Stack::class)
    fun `summarizeIncorporationPreview splits matching local-only and cloud-only entries`(stack: Stack) {
        val preview = LocalIncorporationPreview(
            scope = SyncScope("col", "epoch", "dev"),
            stack = stack,
            fingerprint = "fp",
            entries = listOf(
                IncorporationEntry("m1", "Matched 1", 1L, "/m1", 10L, matching = true, items = emptyList()),
                IncorporationEntry("m2", "Matched 2", 1L, "/m2", 11L, matching = true, items = emptyList()),
                IncorporationEntry("l1", "Local Only", 1L, "/l1", 12L, matching = false, items = emptyList()),
                IncorporationEntry("c1", "Cloud Only 1", 1L, "/c1", null, matching = false, items = emptyList()),
                IncorporationEntry("c2", "Cloud Only 2", 1L, "/c2", null, matching = false, items = emptyList()),
                IncorporationEntry("c3", "Cloud Only 3", 1L, "/c3", null, matching = false, items = emptyList()),
            ),
            discrepancies = listOf(
                SyncDiscrepancy(
                    source = SyncDiscrepancySource.LOCAL_CURRENT,
                    subjectName = "Matched 1",
                    field = Field.FAVORITE,
                    localValue = SyncDisplayValue.BooleanVal(true),
                    sharedValues = listOf(SyncDisplayValue.BooleanVal(false)),
                    editionStableId = "m1",
                ),
            ),
            categoryAssociations = emptyList(),
            excludedCount = 0,
            categoryIdentities = emptyMap(),
        )

        summarizeIncorporationPreview(preview) shouldBe IncorporationPreviewSummaryCounts(
            matching = 2,
            localOnly = 1,
            cloudOnly = 3,
            differences = 1,
        )
    }
}
