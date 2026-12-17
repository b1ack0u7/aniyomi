package eu.kanade.domain.extension.anime.interactor

import android.content.pm.PackageInfo
import androidx.core.content.pm.PackageInfoCompat
import eu.kanade.domain.source.service.SourcePreferences
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import mihon.domain.extensionstore.anime.repository.AnimeExtensionStoreRepository
import mihon.domain.extensionstore.model.ExtensionStore
import tachiyomi.core.common.preference.getAndSet

class TrustAnimeExtension(
    private val animeExtensionStoreRepository: AnimeExtensionStoreRepository,
    private val preferences: SourcePreferences,
) {

    suspend fun isTrusted(pkgInfo: PackageInfo, fingerprints: List<String>): Boolean {
        val trustedFingerprints = animeExtensionStoreRepository.getAll()
            .filterNot { ExtensionStore.isPlaceholderSigningKey(it.signingKey) }
            .mapTo(HashSet()) { ExtensionStore.normalizeSigningKey(it.signingKey) }
        val key = "${pkgInfo.packageName}:${PackageInfoCompat.getLongVersionCode(pkgInfo)}:${fingerprints.last()}"
        return fingerprints.any { ExtensionStore.normalizeSigningKey(it) in trustedFingerprints } ||
            key in preferences.trustedExtensions().get()
    }

    fun trust(pkgName: String, versionCode: Long, signatureHash: String) {
        preferences.trustedExtensions().getAndSet { exts ->
            // Remove previously trusted versions
            val removed = exts.filterNot { it.startsWith("$pkgName:") }.toMutableSet()

            removed.also { it += "$pkgName:$versionCode:$signatureHash" }
        }
    }

    fun changes(): Flow<Unit> = merge(
        animeExtensionStoreRepository.subscribeAll()
            .map { stores -> stores.mapTo(HashSet()) { ExtensionStore.normalizeSigningKey(it.signingKey) } }
            .distinctUntilChanged()
            .drop(1),
        preferences.trustedExtensions().changes().distinctUntilChanged().drop(1),
    ).map {}

    fun revokeAll() {
        preferences.trustedExtensions().delete()
    }
}
