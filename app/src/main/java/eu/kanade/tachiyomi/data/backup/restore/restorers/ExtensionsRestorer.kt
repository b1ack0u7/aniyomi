package eu.kanade.tachiyomi.data.backup.restore.restorers

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import aniyomi.domain.sync.causal.Stack
import eu.kanade.domain.extension.anime.interactor.TrustAnimeExtension
import eu.kanade.domain.extension.manga.interactor.TrustMangaExtension
import eu.kanade.tachiyomi.data.backup.models.BackupExtension
import eu.kanade.tachiyomi.extension.InstallStep
import eu.kanade.tachiyomi.extension.anime.AnimeExtensionManager
import eu.kanade.tachiyomi.extension.anime.util.AnimeExtensionLoader
import eu.kanade.tachiyomi.extension.manga.MangaExtensionManager
import eu.kanade.tachiyomi.extension.manga.util.MangaExtensionLoader
import eu.kanade.tachiyomi.extension.sync.CloudExtensionCandidate
import eu.kanade.tachiyomi.extension.sync.ExtensionInstallationBusy
import eu.kanade.tachiyomi.extension.sync.sha256
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.util.zip.ZipFile

class ExtensionsRestorer(private val context: Context) {
    suspend fun restoreExtensions(extensions: List<BackupExtension>) {
        extensions.forEach { requestInstall(it) }
    }

    internal suspend fun requestInstall(
        extension: BackupExtension,
        guard: () -> Unit = {},
        onRequested: () -> Unit = {},
    ): ExtensionRestoreOutcome {
        val file = File.createTempFile("extension-restore-", ".apk", context.cacheDir)
        try {
            file.writeBytes(extension.apk)
            val info = context.packageManager.getPackageArchiveInfo(file.absolutePath, PACKAGE_FLAGS)
                ?.takeIf { it.packageName == extension.pkgName }
                ?: return failure(ExtensionRestoreFailure.INVALID_APK)
            val candidate = candidate(info, file) ?: return failure(ExtensionRestoreFailure.UNSUPPORTED_EXTENSION)
            val installed = installedInfo(extension.pkgName, candidate.stacks)
            if (installed != null &&
                candidate.stacks.any { stack ->
                    installed.reqFeatures.orEmpty().none { it.name == extensionFeature(stack) }
                }
            ) {
                return failure(ExtensionRestoreFailure.UNSUPPORTED_EXTENSION)
            }
            val installedFile = installed?.applicationInfo?.sourceDir?.let(::File)?.takeIf { it.isFile }
            if (installed != null && installedFile == null) return failure(ExtensionRestoreFailure.INVALID_APK)
            val existing = existingExtensionRestoreOutcome(
                ExtensionRestoreArtifact(candidate.versionCode, candidate.signatureHashes, candidate.sha256),
                installed?.let {
                    val effectiveFile = checkNotNull(installedFile)
                    val effectiveCandidate = this.candidate(it, effectiveFile)
                    ExtensionRestoreArtifact(
                        PackageInfoCompat.getLongVersionCode(it),
                        MangaExtensionLoader.getSignatures(it).orEmpty().toSet(),
                        sha256(effectiveFile),
                        usable = effectiveCandidate != null &&
                            compatibleArtifact(effectiveFile, effectiveCandidate, checkInstalledVersion = false),
                    )
                },
                installed?.let { trusted(it, candidate.stacks) } ?: false,
            )
            if (existing != null) {
                guard()
                return existing
            }
            val valid = compatibleArtifact(file, candidate, checkInstalledVersion = true)
            if (!valid) return failure(ExtensionRestoreFailure.UNSUPPORTED_EXTENSION)
            val worker = currentCoroutineContext()
            val eligible = {
                worker.ensureActive()
                guard()
                true
            }
            guard()
            val step = when (candidate.stacks.first()) {
                Stack.MANGA -> Injekt.get<MangaExtensionManager>().installFromBackup(
                    file,
                    candidate,
                    eligible,
                    onRequested,
                )
                Stack.ANIME -> Injekt.get<AnimeExtensionManager>().installFromBackup(
                    file,
                    candidate,
                    eligible,
                    onRequested,
                )
            }
            guard()
            return when (step) {
                InstallStep.Installed -> {
                    val confirmed = installedInfo(extension.pkgName, candidate.stacks)
                        ?: return failure(ExtensionRestoreFailure.INSTALLATION_FAILED)
                    val confirmedFile = confirmed.applicationInfo?.sourceDir?.let(::File)
                    if (confirmedFile?.isFile != true || sha256(confirmedFile) != candidate.sha256) {
                        return failure(ExtensionRestoreFailure.INSTALLATION_FAILED)
                    }
                    val pendingTrust = !trusted(confirmed, candidate.stacks)
                    ExtensionRestoreOutcome(
                        if (pendingTrust) ExtensionRestoreState.PENDING_TRUST else ExtensionRestoreState.INSTALLED,
                        pendingTrust = pendingTrust,
                    )
                }
                InstallStep.Idle -> ExtensionRestoreOutcome(ExtensionRestoreState.CANCELLED)
                else -> failure(ExtensionRestoreFailure.INSTALLATION_FAILED)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: ExtensionInstallationBusy) {
            return failure(ExtensionRestoreFailure.INSTALLATION_BUSY)
        } catch (_: Exception) {
            return failure(ExtensionRestoreFailure.INSTALLATION_FAILED)
        } finally {
            file.delete()
        }
    }

    internal suspend fun checkInstalledTrust(packageName: String): ExtensionRestoreOutcome? {
        val info = installedInfo(packageName, Stack.entries.toSet()) ?: return null
        val stacks = extensionStacks(info)
        if (stacks.isEmpty()) return null
        return if (trusted(info, stacks)) {
            null
        } else {
            ExtensionRestoreOutcome(ExtensionRestoreState.PENDING_TRUST, pendingTrust = true)
        }
    }

    private fun extensionStacks(info: PackageInfo): Set<Stack> = buildSet {
        if (info.reqFeatures.orEmpty().any { it.name == "tachiyomi.extension" }) add(Stack.MANGA)
        if (info.reqFeatures.orEmpty().any { it.name == "tachiyomi.animeextension" }) add(Stack.ANIME)
    }

    private fun installedInfo(packageName: String, stacks: Set<Stack>): PackageInfo? = stacks.mapNotNull {
        when (it) {
            Stack.MANGA -> MangaExtensionLoader.getMangaExtensionPackageInfoFromPkgName(context, packageName)
            Stack.ANIME -> AnimeExtensionLoader.getAnimeExtensionPackageInfoFromPkgName(context, packageName)
        }
    }.maxByOrNull { PackageInfoCompat.getLongVersionCode(it) } ?: try {
        context.packageManager.getPackageInfo(packageName, PACKAGE_FLAGS)
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

    private fun compatibleArtifact(
        file: File,
        candidate: CloudExtensionCandidate,
        checkInstalledVersion: Boolean,
    ): Boolean = candidate.stacks.all {
        when (it) {
            Stack.MANGA -> MangaExtensionLoader.isValidCloudApk(context, file, candidate, checkInstalledVersion)
            Stack.ANIME -> AnimeExtensionLoader.isValidCloudApk(context, file, candidate, checkInstalledVersion)
        }
    }

    private fun extensionFeature(stack: Stack): String = when (stack) {
        Stack.MANGA -> "tachiyomi.extension"
        Stack.ANIME -> "tachiyomi.animeextension"
    }

    private suspend fun trusted(info: PackageInfo, stacks: Set<Stack>): Boolean {
        val signatures = MangaExtensionLoader.getSignatures(info).orEmpty()
        if (signatures.isEmpty()) return false
        return stacks.all {
            when (it) {
                Stack.MANGA -> Injekt.get<TrustMangaExtension>().isTrusted(info, signatures)
                Stack.ANIME -> Injekt.get<TrustAnimeExtension>().isTrusted(info, signatures)
            }
        }
    }

    private fun candidate(info: PackageInfo, file: File): CloudExtensionCandidate? {
        val stacks = buildSet {
            if (info.reqFeatures.orEmpty().any { it.name == "tachiyomi.extension" }) add(Stack.MANGA)
            if (info.reqFeatures.orEmpty().any { it.name == "tachiyomi.animeextension" }) add(Stack.ANIME)
        }
        if (stacks.isEmpty()) return null
        val version = info.versionName ?: return null
        val metadata = info.applicationInfo?.metaData
        val libraries = stacks.associateWith {
            when (it) {
                Stack.MANGA -> metadata?.getFloat("tachiyomix.extensionLib")?.takeUnless { it == 0.0f }
                    ?.toString()?.toDoubleOrNull() ?: version.substringBeforeLast('.').toDoubleOrNull()
                Stack.ANIME -> version.substringBeforeLast('.').toDoubleOrNull()
            } ?: return null
        }
        val signatures = MangaExtensionLoader.getSignatures(info).orEmpty().toSet()
        if (signatures.isEmpty()) return null
        val digest = sha256(file)
        val abis = ZipFile(file).use { zip ->
            zip.entries().asSequence().map { it.name }.filter { it.startsWith("lib/") && it.endsWith(".so") }
                .map { it.substringAfter("lib/").substringBefore('/') }.toSet()
        }
        return CloudExtensionCandidate(
            artifactId = digest,
            packageName = info.packageName,
            versionCode = PackageInfoCompat.getLongVersionCode(info),
            versionName = version,
            name = info.packageName,
            libVersion = libraries.values.first(),
            lang = "all",
            isNsfw = false,
            stacks = stacks,
            signatureHashes = signatures,
            sha256 = digest,
            size = file.length(),
            permissionGeneration = "local-backup",
            minSdk = info.applicationInfo?.minSdkVersion ?: 26,
            abis = abis,
            libVersions = libraries,
        )
    }

    private fun failure(reason: ExtensionRestoreFailure) = ExtensionRestoreOutcome(
        ExtensionRestoreState.INCOMPATIBLE.takeIf {
            reason in setOf(ExtensionRestoreFailure.INVALID_APK, ExtensionRestoreFailure.UNSUPPORTED_EXTENSION)
        } ?: ExtensionRestoreState.FAILED,
        failure = reason,
    )

    companion object {
        @Suppress("DEPRECATION")
        private val PACKAGE_FLAGS = PackageManager.GET_CONFIGURATIONS or PackageManager.GET_META_DATA or
            PackageManager.GET_SIGNATURES or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) PackageManager.GET_SIGNING_CERTIFICATES else 0
    }
}
