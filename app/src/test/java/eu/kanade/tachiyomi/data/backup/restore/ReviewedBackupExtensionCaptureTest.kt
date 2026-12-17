package eu.kanade.tachiyomi.data.backup.restore

import android.content.Context
import aniyomi.domain.sync.causal.Stack
import eu.kanade.tachiyomi.data.backup.create.creators.ExtensionsBackupCreator
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupExtension
import eu.kanade.tachiyomi.data.backup.restore.restorers.ExtensionRestoreOutcome
import eu.kanade.tachiyomi.data.backup.restore.restorers.ExtensionRestoreState
import eu.kanade.tachiyomi.extension.anime.AnimeExtensionManager
import eu.kanade.tachiyomi.extension.manga.MangaExtensionManager
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.shouldBe
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.protobuf.ProtoBuf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class ReviewedBackupExtensionCaptureTest {

    @TempDir
    lateinit var tempDir: File

    @Test
    fun `captureForReview is trust-independent targets only requested packages and deduplicates canonical APKs`() {
        val context = mockk<Context>(relaxed = true)
        val animeManager = mockk<AnimeExtensionManager>()
        val mangaManager = mockk<MangaExtensionManager>()
        val creator = ExtensionsBackupCreator(context, animeManager, mangaManager)

        val sharedApk = File(tempDir, "shared.apk").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val fallbackApk = File(tempDir, "fallback.apk").apply { writeBytes(byteArrayOf(5, 6, 7)) }
        val resolvedPackages = mutableListOf<Pair<String, Stack>>()

        val result = creator.captureForReview(
            packageNames = listOf("pkg.shared", "pkg.missing", "pkg.fallback", "pkg.shared"),
            resolveFile = { pkg, stack ->
                resolvedPackages += pkg to stack
                when (pkg) {
                    "pkg.shared" -> sharedApk
                    else -> null
                }
            },
            fallbackFile = { pkg -> if (pkg == "pkg.fallback") fallbackApk else null },
        )

        result shouldContainExactly listOf(
            BackupExtension("pkg.shared", byteArrayOf(1, 2, 3, 4)),
            BackupExtension("pkg.fallback", byteArrayOf(5, 6, 7)),
        )
        resolvedPackages.map { it.first }.distinct() shouldContainExactly listOf(
            "pkg.shared",
            "pkg.missing",
            "pkg.fallback",
        )
        coVerify(exactly = 0) { animeManager.getInstalledExtensions() }
        coVerify(exactly = 0) { mangaManager.getInstalledExtensions() }
    }

    @Test
    fun `captureForReview scales linearly when invoked per package across N extensions`() {
        val context = mockk<Context>(relaxed = true)
        val creator = ExtensionsBackupCreator(context, mockk(), mockk())
        val packages = (1..25).map { "pkg.ext.$it" }
        val files = packages.associateWith { pkg ->
            File(tempDir, "$pkg.apk").apply { writeBytes(pkg.encodeToByteArray()) }
        }
        val fileLookups = AtomicInteger(0)

        for (pkg in packages) {
            val captured = creator.captureForReview(
                packageNames = listOf(pkg),
                resolveFile = { requested, stack ->
                    fileLookups.incrementAndGet()
                    if (stack == Stack.MANGA) files[requested] else null
                },
            )
            captured.single().pkgName shouldBe pkg
        }

        // 2 stacks (Anime + Manga) x 25 targeted packages = 50 lookups, never 25 x 25 = 625.
        fileLookups.get() shouldBe 50
    }

    @Test
    fun `captureForReview rejects conflicting APK bytes across anime and manga stacks`() {
        val context = mockk<Context>(relaxed = true)
        val creator = ExtensionsBackupCreator(context, mockk(), mockk())
        val animeApk = File(tempDir, "anime.apk").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val mangaApk = File(tempDir, "manga.apk").apply { writeBytes(byteArrayOf(4, 5, 6)) }

        shouldThrow<IllegalStateException> {
            creator.captureForReview(
                packageNames = listOf("pkg.conflict"),
                resolveFile = { _, stack -> if (stack == Stack.ANIME) animeApk else mangaApk },
            )
        }
    }

    @Test
    fun `collectPendingTrustForMatchedExtensions emits PENDING_TRUST for identical untrusted APKs`() =
        runBlocking<Unit> {
            val planner = ReviewedBackupPlanner(ProtoBuf)
            val untrusted = BackupExtension("pkg.untrusted", byteArrayOf(1, 2, 3))
            val trusted = BackupExtension("pkg.trusted", byteArrayOf(4, 5, 6))
            val decided = BackupExtension("pkg.decided", byteArrayOf(7, 8, 9))
            val mismatched = BackupExtension("pkg.changed", byteArrayOf(10, 11, 12))
            val all = listOf(untrusted, trusted, decided, mismatched)
            val remoteFingerprints = planner.fingerprints(Backup(backupExtensions = all))

            val untrustedId = ReviewedBackupSection.EXTENSIONS.id(untrusted.pkgName)
            val trustedId = ReviewedBackupSection.EXTENSIONS.id(trusted.pkgName)
            val decidedId = ReviewedBackupSection.EXTENSIONS.id(decided.pkgName)
            val mismatchedId = ReviewedBackupSection.EXTENSIONS.id(mismatched.pkgName)

            val observations = mapOf(
                untrustedId to remoteFingerprints.getValue(untrustedId),
                trustedId to remoteFingerprints.getValue(trustedId),
                decidedId to remoteFingerprints.getValue(decidedId),
                mismatchedId to "different-fingerprint",
            )
            val decisions = mapOf(decidedId to ReviewedBackupChoice.USE_BACKUP)
            val results = mutableMapOf<String, ExtensionRestoreOutcome>()
            val callbacks = mutableListOf<Pair<String, ExtensionRestoreOutcome>>()
            val checked = mutableListOf<String>()

            collectPendingTrustForMatchedExtensions(
                backupExtensions = all,
                decisions = decisions,
                observations = observations,
                remoteFingerprints = remoteFingerprints,
                extensionResults = results,
                guard = {},
                checkInstalledTrust = { pkg ->
                    checked += pkg
                    if (pkg == "pkg.untrusted") {
                        ExtensionRestoreOutcome(ExtensionRestoreState.PENDING_TRUST, pendingTrust = true)
                    } else {
                        null
                    }
                },
                onExtensionResult = { pkg, outcome -> callbacks += pkg to outcome },
            )

            checked shouldContainExactly listOf("pkg.untrusted", "pkg.trusted")
            results.keys shouldContainExactly setOf("pkg.untrusted")
            results shouldContainKey "pkg.untrusted"
            results.getValue("pkg.untrusted") shouldBe
                ExtensionRestoreOutcome(ExtensionRestoreState.PENDING_TRUST, pendingTrust = true)
            callbacks shouldContainExactly listOf(
                "pkg.untrusted" to ExtensionRestoreOutcome(ExtensionRestoreState.PENDING_TRUST, pendingTrust = true),
            )
        }
}
