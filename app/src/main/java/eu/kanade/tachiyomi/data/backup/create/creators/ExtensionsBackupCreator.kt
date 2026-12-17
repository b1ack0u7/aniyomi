package eu.kanade.tachiyomi.data.backup.create.creators

import android.content.Context
import android.content.pm.PackageManager
import aniyomi.domain.sync.causal.Stack
import eu.kanade.tachiyomi.data.backup.models.BackupExtension
import eu.kanade.tachiyomi.extension.anime.AnimeExtensionManager
import eu.kanade.tachiyomi.extension.anime.util.AnimeExtensionLoader
import eu.kanade.tachiyomi.extension.manga.MangaExtensionManager
import eu.kanade.tachiyomi.extension.manga.util.MangaExtensionLoader
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File

class ExtensionsBackupCreator(
    private val context: Context,
    private val animeExtensionManager: AnimeExtensionManager = Injekt.get(),
    private val mangaExtensionManager: MangaExtensionManager = Injekt.get(),
    private val extensionFile: (String, Stack) -> File? = { packageName, stack ->
        when (stack) {
            Stack.ANIME -> AnimeExtensionLoader.getExportableExtensionFile(context, packageName)
            Stack.MANGA -> MangaExtensionLoader.getExportableExtensionFile(context, packageName)
        }
    },
) {
    suspend operator fun invoke(): List<BackupExtension> {
        val installedExtensions = linkedMapOf<String, BackupExtension>()
        fun capture(packageName: String, stack: Stack) {
            val file = checkNotNull(extensionFile(packageName, stack)) { "Extension APK is not exportable" }
            val next = BackupExtension(packageName, file.readBytes())
            val previous = installedExtensions[packageName]
            check(previous == null || previous == next) { "Extension stacks use different APKs for the same package" }
            installedExtensions[packageName] = next
        }
        animeExtensionManager.getInstalledExtensions().forEach { capture(it.pkgName, Stack.ANIME) }
        mangaExtensionManager.getInstalledExtensions().forEach { capture(it.pkgName, Stack.MANGA) }
        return installedExtensions.values.toList()
    }

    fun captureForReview(packageNames: Collection<String>): List<BackupExtension> = captureForReview(
        packageNames = packageNames,
        resolveFile = { packageName, stack ->
            when (stack) {
                Stack.ANIME -> AnimeExtensionLoader.getEffectiveExtensionFile(context, packageName)
                Stack.MANGA -> MangaExtensionLoader.getEffectiveExtensionFile(context, packageName)
            }
        },
        fallbackFile = ::packageSourceFile,
    )

    internal fun captureForReview(
        packageNames: Collection<String>,
        resolveFile: (String, Stack) -> File?,
        fallbackFile: (String) -> File? = { null },
    ): List<BackupExtension> {
        val captured = mutableListOf<BackupExtension>()
        for (packageName in packageNames.distinct()) {
            val stackFiles = listOfNotNull(
                resolveFile(packageName, Stack.ANIME),
                resolveFile(packageName, Stack.MANGA),
            )
            val candidates = stackFiles.ifEmpty { listOfNotNull(fallbackFile(packageName)) }
            if (candidates.isEmpty()) continue
            val uniqueFiles = candidates.distinctBy { file ->
                runCatching { file.canonicalFile }.getOrDefault(file.absoluteFile)
            }
            var chosen: BackupExtension? = null
            for (file in uniqueFiles) {
                val next = BackupExtension(packageName, file.readBytes())
                check(chosen == null || chosen == next) {
                    "Extension stacks use different APKs for the same package"
                }
                chosen = next
            }
            if (chosen != null) captured += chosen
        }
        return captured
    }

    private fun packageSourceFile(packageName: String): File? = try {
        context.packageManager.getPackageInfo(packageName, 0)?.applicationInfo?.sourceDir
            ?.let(::File)
            ?.takeIf { it.isFile }
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }
}
